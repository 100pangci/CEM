package dev.cem.runtime.install

import dev.cem.contract.ExtensionInstallation
import dev.cem.runtime.install.crx.Crx3Verifier
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.CopyOption
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Offline, browser-independent installation registry and immutable snapshot store.
 *
 * ## Contract
 * - [root] must already exist, must be a directory, must not be a symbolic link,
 *   and should be owned by the calling application. On filesystems that expose
 *   POSIX permissions, group/other write access is rejected.
 * - The root is single-owner: one [InstallationStore] instance (or process) at a
 *   time. Operations are serialized in-process, but no cross-process lock is
 *   taken. A second writer can break transactional assumptions.
 * - Untrusted payload paths are never used as filesystem paths. An entire
 *   payload lives in one sealed, length-bounded snapshot file.
 * - `installUnpacked` additionally requires [java.nio.file.SecureDirectoryStream]
 *   and a private staging directory; it fails closed on filesystems without
 *   race-free directory handles.
 *
 * ## Updates and revocation
 * - New installs start disabled. The host enables them explicitly with [setEnabled].
 * - A new revision rotates `identity.installationId`, increments
 *   [InstalledExtension.generation] and must have a strictly greater numeric version.
 * - Enabling/disabling increments [InstalledExtension.generation] without rotating identity,
 *   so the runtime can revoke leases bound to the old generation.
 * - A failed install/update commits nothing. The previous revision remains active.
 *
 * No network, no execution of extension code and no Android host integration.
 */
internal class InstallationStore(
    root: Path,
    private val limits: InstallLimits = InstallLimits(),
) {
    private val lock = Any()
    private val root: Path
    private val extensionsDir: Path
    private val tmpDir: Path
    private val trashDir: Path

    init {
        val candidate = root.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(candidate) ||
            !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw InstallException(
                InstallFailure.INVALID_ROOT,
                "store root must be an existing directory",
            )
        }
        val real = try {
            candidate.toRealPath()
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.INVALID_ROOT,
                "store root cannot be resolved",
                exception,
            )
        }
        requirePrivateDirectory(real)
        this.root = real
        this.extensionsDir = ensureChildDirectory(real, "extensions")
        this.tmpDir = ensureChildDirectory(real, "tmp")
        this.trashDir = ensureChildDirectory(real, "trash")
        initializeMarker()
        synchronized(lock) { recover() }
    }

    /**
     * Installs or updates from a ZIP stream. The stream is caller-owned and is
     * not closed. `updateId` is a trusted host-supplied identifier of an
     * existing extension; it is required to update an already-installed id.
     */
    fun installZip(
        input: InputStream,
        grantedPermissions: Set<String> = emptySet(),
        updateId: String? = null,
    ): InstalledExtension = synchronized(lock) {
        val targetId = updateId?.let(InstallPaths::requireExtensionId)
        val prepared = stageZip(input, InstallSource.ZIP)
        installPreparedLocked(prepared, grantedPermissions, targetId)
    }

    /**
     * Installs or updates from a private unpacked staging directory.
     *
     * Fails closed with [InstallFailure.UNSUPPORTED_SOURCE] unless the
     * filesystem provides [java.nio.file.SecureDirectoryStream]. Symlinks and
     * non-regular entries are rejected. See the class contract for the
     * single-owner and staging restrictions.
     */
    fun installUnpacked(
        directory: Path,
        grantedPermissions: Set<String> = emptySet(),
        updateId: String? = null,
    ): InstalledExtension = synchronized(lock) {
        val targetId = updateId?.let(InstallPaths::requireExtensionId)
        val prepared = stageUnpacked(directory, InstallSource.UNPACKED)
        installPreparedLocked(prepared, grantedPermissions, targetId)
    }

    /**
     * The consent preview and commit share the same staged, disk-backed
     * snapshot. [discard] releases the staging file when a preview is cancelled
     * or expires; a successful commit atomically moves it instead.
     */
    internal class Prepared internal constructor(
        internal val owner: InstallationStore,
        internal val staged: StagedSnapshot,
        internal val resources: ResourceSnapshot,
        internal val parsed: InstallSupport.ParsedManifest,
        val source: InstallSource,
        internal val signedIdentity: SignedIdentity? = null,
    ) {
        val manifest get() = parsed.manifest

        /** Declared-versus-executable compatibility view for consent and diagnostics. */
        val compatibility get() = parsed.installable

        val extensionId get() = signedIdentity?.extensionId

        val verifiedRelease: VerifiedRelease? get() = signedIdentity?.release

        internal fun discard() {
            staged.discard()
        }
    }

    internal data class SignedIdentity(
        val extensionId: String,
        val developerKeySha256: String,
        val release: VerifiedRelease,
    )

    /** SAF folder staging uses ZIP framing but retains its actual source. */
    fun prepareLocal(input: InputStream, isDirectory: Boolean): Prepared {
        val buffered = BufferedInputStream(NonClosingInputStream(input))
        if (isDirectory) return prepareZip(buffered, InstallSource.UNPACKED)
        buffered.mark(4)
        val isCrx = listOf('C', 'r', '2', '4').all { buffered.read() == it.code }
        buffered.reset()
        return if (isCrx) {
            prepareCrx(buffered)
        } else {
            prepareZip(buffered)
        }
    }

    fun prepareCrx(input: InputStream, expectedStoreId: String? = null): Prepared =
        Crx3Verifier.withVerifiedPayload(input, limits, tmpDir, expectedStoreId) { release, payload ->
            val source = if (expectedStoreId == null) InstallSource.SIGNED_CRX else InstallSource.CHROME_WEB_STORE
            val signed = SignedIdentity(
                release.extensionId, release.developerKeySha256,
                VerifiedRelease(release.packageSha256, release.publisherKeySha256.takeIf { source == InstallSource.CHROME_WEB_STORE }),
            )
            if (source == InstallSource.CHROME_WEB_STORE &&
                (signed.release.publisherKeySha256 == null || signed.extensionId != expectedStoreId)
            ) {
                throw InstallException(InstallFailure.CRX_SIGNATURE_REJECTED, "store proof or requested identity missing")
            }
            val prepared = stageZip(payload, source, signed)
            try {
                val manifestKey = InstallSupport.validateKey(prepared.manifest.key, limits)
                if (manifestKey != null && InstallSupport.fingerprint(manifestKey) != release.developerKeySha256) {
                    throw InstallException(
                        InstallFailure.RELEASE_IDENTITY_MISMATCH,
                        "manifest key does not match the signed developer key",
                    )
                }
                prepared
            } catch (error: Throwable) {
                prepared.discard()
                throw error
            }
        }

    fun prepareZip(input: InputStream, source: InstallSource = InstallSource.ZIP): Prepared {
        require(!source.isSigned)
        return stageZip(input, source)
    }

    /**
     * Streams a ZIP payload into a private disk-backed snapshot without
     * materialising the archive in memory, then validates the manifest and its
     * executable resource references.
     */
    private fun stageZip(
        input: InputStream,
        source: InstallSource,
        signedIdentity: SignedIdentity? = null,
    ): Prepared {
        val staged = SealedSnapshot.stage(tmpDir, limits) { writer ->
            ZipArchiveReader.read(input, limits, writer)
        }
        return prepareStaged(staged, source, signedIdentity)
    }

    private fun stageUnpacked(
        directory: Path,
        source: InstallSource,
        signedIdentity: SignedIdentity? = null,
    ): Prepared {
        val staged = SealedSnapshot.stage(tmpDir, limits) { writer ->
            SecureDirectoryArchiveReader.read(directory, limits, writer)
        }
        return prepareStaged(staged, source, signedIdentity)
    }

    private fun prepareStaged(
        staged: StagedSnapshot,
        source: InstallSource,
        signedIdentity: SignedIdentity?,
    ): Prepared {
        try {
            val resources = staged.resources()
            val parsed = parsePayload(resources)
            validateContentScripts(resources, parsed)
            return Prepared(this, staged, resources, parsed, source, signedIdentity)
        } catch (error: Throwable) {
            staged.discard()
            throw error
        }
    }

    fun installPrepared(prepared: Prepared, grants: Set<String>, updateId: String?): InstalledExtension =
        synchronized(lock) {
            require(prepared.owner === this)
            installPreparedLocked(prepared, grants, updateId?.let(InstallPaths::requireExtensionId))
        }

    /**
     * A preview is consumed by commit: on success its staged snapshot is moved
     * into the extension directory, and on failure the staging file is removed.
     */
    private fun installPreparedLocked(
        prepared: Prepared,
        grants: Set<String>,
        updateId: String?,
    ): InstalledExtension = try {
        installFiles(prepared, grants, updateId)
    } catch (error: Throwable) {
        prepared.discard()
        throw error
    }

    fun checkPreparedUpdate(prepared: Prepared, existing: InstalledExtension) {
        require(prepared.owner === this)
        val key = InstallSupport.validateKey(prepared.manifest.key, limits)
        checkReleaseUpdate(existing, prepared.source, prepared.signedIdentity, key, prepared.manifest.version.text)
    }

    /** Returns all readable installations, sorted by extension id. */
    fun list(): List<InstalledExtension> = summarize { it }

    /** Project one revision at a time, so a metadata-only caller need not hold all snapshots. */
    fun <T> summarize(transform: (InstalledExtension) -> T): List<T> = synchronized(lock) {
        val result = mutableListOf<Pair<String, T>>()
        val stream = try {
            Files.newDirectoryStream(extensionsDir)
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot list installed extensions",
                exception,
            )
        }
        stream.use { entries ->
            for (entry in entries) {
                val name = entry.fileName?.toString() ?: continue
                if (!InstallPaths.isExtensionId(name)) continue
                if (!isExtensionDirectory(entry)) continue
                val loaded = try {
                    loadDirectory(name, entry)
                } catch (_: InstallException) {
                    null
                } catch (_: IOException) {
                    null
                }
                if (loaded != null) result += loaded.id to transform(loaded)
            }
        }
        result.sortedBy { it.first }.map { it.second }
    }

    fun get(id: String): InstalledExtension = synchronized(lock) {
        val extensionId = InstallPaths.requireExtensionId(id)
        requireLoad(extensionId, extensionDirectory(extensionId))
    }

    /**
     * Enables or disables an installation. A state change increments
     * [InstalledExtension.generation]; the runtime must revoke leases bound to
     * the previous generation.
     */
    fun setEnabled(id: String, enabled: Boolean): InstalledExtension = synchronized(lock) {
        val current = get(id)
        revise(current, enabled, current.grantedPermissions)
    }

    fun setGrantedPermissions(id: String, grants: Set<String>): InstalledExtension = synchronized(lock) {
        val current = get(id)
        revise(current, current.enabled, InstallSupport.validatePermissions(current.manifest.permissions, grants))
    }

    private fun revise(current: InstalledExtension, enabled: Boolean, grants: Set<String>): InstalledExtension {
        if (current.enabled == enabled && current.grantedPermissions == grants) return current
        val state = StoredState(
            extensionId = current.id,
            installationId = current.identity.installationId,
            generation = incrementGeneration(current.generation),
            enabled = enabled,
            grantedPermissions = grants,
            snapshot = current.snapshotName,
            keyFingerprint = current.keyFingerprint,
            source = current.source,
            verifiedRelease = current.verifiedRelease,
        )
        val updated = InstalledExtension(
            identity = current.identity,
            manifest = current.manifest,
            manifestJson = current.manifestJson,
            enabled = enabled,
            grantedPermissions = grants,
            generation = state.generation,
            snapshotName = current.snapshotName,
            keyFingerprint = current.keyFingerprint,
            source = current.source,
            verifiedRelease = current.verifiedRelease,
            compatibility = current.compatibility,
            resources = current.resources,
            limits = limits,
        )
        writeState(extensionDirectory(current.id), state)
        return updated
    }

    /** Removes an installation. The id must currently exist. */
    fun uninstall(id: String) = synchronized(lock) {
        val extensionId = InstallPaths.requireExtensionId(id)
        val directory = extensionDirectory(extensionId)
        if (!isExtensionDirectory(directory)) {
            throw InstallException(
                InstallFailure.NOT_FOUND,
                "extension is not installed",
            )
        }

        val target = trashDir.resolve("$extensionId-${InstallSupport.randomToken()}")
        try {
            atomicMove(directory, target, replace = false)
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot uninstall extension atomically",
                exception,
            )
        }
        runCatching { deleteTree(target) }
    }

    private fun parsePayload(resources: ResourceSnapshot): InstallSupport.ParsedManifest {
        val manifestBytes = resources.readBounded(MANIFEST_FILE, limits.maxManifestBytes.toLong())
        if (manifestBytes == null) {
            if (resources.contains(MANIFEST_FILE)) {
                throw InstallException(
                    InstallFailure.LIMIT_EXCEEDED,
                    "manifest.json exceeds the ${limits.maxManifestBytes} byte limit",
                )
            }
            throw InstallException(
                InstallFailure.MISSING_MANIFEST,
                "payload does not contain manifest.json at its root",
            )
        }
        return InstallSupport.parseManifest(manifestBytes, limits)
    }

    /**
     * Validates every resource the executable subset can actually reach. Only
     * [InstallSupport.ParsedManifest.manifest] content scripts are read; an
     * unsupported declaration is retained for consent but never expands the set
     * of files CEM is willing to load.
     */
    private fun validateContentScripts(
        resources: ResourceSnapshot,
        parsed: InstallSupport.ParsedManifest,
    ) {
        for (raw in parsed.manifest.contentScripts.flatMap { it.js }.distinct()) {
            val path = InstallPaths.normalizeFilePath(raw, limits)
            val bytes = resources.readBounded(path, limits.maxTextBytes)
            if (bytes == null) {
                if (resources.contains(path)) {
                    throw InstallException(
                        InstallFailure.LIMIT_EXCEEDED,
                        "content script exceeds the text limit",
                    )
                }
                throw InstallException(
                    InstallFailure.NOT_FOUND,
                    "declared content script is missing",
                )
            }
            InstallSupport.decodeUtf8(bytes, InstallFailure.INVALID_TEXT, "content script")
        }
    }

    private fun installFiles(
        prepared: Prepared,
        grantedInput: Set<String>,
        updateId: String?,
    ): InstalledExtension {
        val parsed = prepared.parsed
        val source = prepared.source
        val signedIdentity = prepared.signedIdentity
        require(source.isSigned == (signedIdentity != null))
        val keyBytes = InstallSupport.validateKey(parsed.manifest.key, limits)
        val keyFingerprint = signedIdentity?.developerKeySha256 ?: InstallSupport.fingerprint(keyBytes)
        val verifiedRelease = signedIdentity?.release
        val granted = InstallSupport.validatePermissions(
            parsed.manifest.permissions,
            grantedInput,
        )

        val existing = if (updateId != null) {
            val directory = extensionDirectory(updateId)
            if (!isExtensionDirectory(directory)) {
                throw InstallException(
                    InstallFailure.NOT_FOUND,
                    "extension to update is not installed",
                )
            }
            requireLoad(updateId, directory)
        } else {
            null
        }

        val extensionId: String
        val installationId: String
        val generation: Long
        val enabled: Boolean
        val previousSnapshot: String?
        if (existing != null) {
            checkReleaseUpdate(existing, source, signedIdentity, keyBytes, parsed.manifest.version.text)
            extensionId = existing.id
            installationId = InstallSupport.randomInstallationId()
            generation = incrementGeneration(existing.generation)
            enabled = existing.enabled
            previousSnapshot = existing.snapshotName
        } else {
            extensionId = signedIdentity?.extensionId
                ?: keyBytes?.let(InstallSupport::deriveExtensionId)
                ?: randomUnusedExtensionId()
            if (Files.exists(extensionDirectory(extensionId), LinkOption.NOFOLLOW_LINKS)) {
                throw InstallException(
                    InstallFailure.ALREADY_INSTALLED,
                    "extension is already installed; pass updateId to update it",
                )
            }
            installationId = InstallSupport.randomInstallationId()
            generation = 1L
            // Installs start disabled. Enabling is an explicit host/user action
            // that also invalidates leases bound to the initial generation.
            enabled = false
            previousSnapshot = null
        }

        val state = StoredState(
            extensionId = extensionId,
            installationId = installationId,
            generation = generation,
            enabled = enabled,
            grantedPermissions = granted.toSortedSet(),
            snapshot = "snapshot-$generation.snap",
            keyFingerprint = keyFingerprint,
            source = source,
            verifiedRelease = verifiedRelease,
        )
        enforceStoreCapacity(existing, prepared.staged)
        val target = commit(
            extensionId = extensionId,
            staged = prepared.staged,
            state = state,
            isNew = existing == null,
            previousSnapshot = previousSnapshot,
        )
        return InstalledExtension(
            identity = ExtensionInstallation(extensionId, installationId),
            manifest = parsed.manifest,
            manifestJson = parsed.manifestJson,
            enabled = enabled,
            grantedPermissions = granted,
            generation = generation,
            snapshotName = state.snapshot,
            keyFingerprint = keyFingerprint,
            source = source,
            verifiedRelease = verifiedRelease,
            compatibility = parsed.installable,
            resources = prepared.staged.resourcesAt(target),
            limits = limits,
        )
    }

    private fun checkReleaseUpdate(
        existing: InstalledExtension,
        source: InstallSource,
        signed: SignedIdentity?,
        manifestKey: ByteArray?,
        version: String,
    ) {
        val fingerprint = signed?.developerKeySha256 ?: InstallSupport.fingerprint(manifestKey)
        val id = signed?.extensionId ?: manifestKey?.let(InstallSupport::deriveExtensionId)
        val sourceChanged = (existing.source.isSigned || source.isSigned) && existing.source != source
        if (sourceChanged || existing.keyFingerprint != fingerprint || (id != null && id != existing.id)) {
            throw InstallException(InstallFailure.RELEASE_IDENTITY_MISMATCH, "update source or developer identity differs")
        }
        if (compareVersions(version, existing.manifest.version.text) <= 0) {
            throw InstallException(InstallFailure.VERSION_NOT_NEWER, "update version must be greater than the installed version")
        }
    }

    /**
     * Atomically moves the already-written staged snapshot into the extension
     * directory and then commits `state.json`. No payload bytes are re-read or
     * re-written here. A failure removes the moved snapshot and, for a first
     * install, the newly created extension directory.
     */
    private fun commit(
        extensionId: String,
        staged: StagedSnapshot,
        state: StoredState,
        isNew: Boolean,
        previousSnapshot: String?,
    ): Path {
        val directory = extensionDirectory(extensionId)
        var createdDirectory = false
        if (isNew) {
            try {
                Files.createDirectory(directory)
                createdDirectory = true
            } catch (_: FileAlreadyExistsException) {
                throw InstallException(
                    InstallFailure.ALREADY_INSTALLED,
                    "extension is already installed",
                )
            } catch (exception: IOException) {
                throw InstallException(
                    InstallFailure.IO,
                    "cannot create extension directory",
                    exception,
                )
            }
        } else if (!isExtensionDirectory(directory)) {
            throw InstallException(
                InstallFailure.NOT_FOUND,
                "extension to update is not installed",
            )
        }

        val target = directory.resolve(state.snapshot)
        var committed = false
        try {
            atomicMove(staged.path, target, replace = false)
            writeState(directory, state)
            committed = true
            if (!isNew && previousSnapshot != null && previousSnapshot != state.snapshot) {
                runCatching { Files.deleteIfExists(directory.resolve(previousSnapshot)) }
            }
            return target
        } catch (exception: InstallException) {
            if (!committed) {
                runCatching { Files.deleteIfExists(target) }
                if (createdDirectory) runCatching { deleteTree(directory) }
            }
            throw exception
        } catch (exception: IOException) {
            if (!committed) {
                runCatching { Files.deleteIfExists(target) }
                if (createdDirectory) runCatching { deleteTree(directory) }
            }
            throw InstallException(
                InstallFailure.IO,
                "cannot commit installation",
                exception,
            )
        }
    }

    private fun requireLoad(
        extensionId: String,
        directory: Path,
    ): InstalledExtension {
        if (!isExtensionDirectory(directory)) {
            throw InstallException(
                InstallFailure.NOT_FOUND,
                "extension is not installed",
            )
        }
        return try {
            loadDirectory(extensionId, directory)
        } catch (exception: InstallException) {
            if (exception.failure == InstallFailure.NOT_FOUND) throw exception
            throw InstallException(
                InstallFailure.CORRUPT_STATE,
                "installed extension state is invalid",
                exception,
                exception.manifestIssues,
            )
        }
    }

    /**
     * Loads and re-validates a stored revision. State, snapshot and manifest are
     * all treated as untrusted on read, even though the root is private.
     */
    private fun loadDirectory(
        extensionId: String,
        directory: Path,
    ): InstalledExtension {
        if (!isExtensionDirectory(directory)) {
            throw InstallException(
                InstallFailure.NOT_FOUND,
                "extension is not installed",
            )
        }
        val statePath = directory.resolve(STATE_FILE)
        val stateBytes = readBoundedFile(
            statePath,
            limits.maxStateBytes.toLong(),
            InstallFailure.CORRUPT_STATE,
        )
        val stateText = InstallSupport.decodeUtf8(
            stateBytes,
            InstallFailure.CORRUPT_STATE,
            "state.json",
        )
        val state = parseState(stateText, extensionId)
        if (state.extensionId != extensionId) {
            throw corruptState("state extension id does not match its directory")
        }

        val snapshotPath = directory.resolve(state.snapshot)
        if (snapshotPath.parent != directory) {
            throw corruptState("snapshot name escapes the extension directory")
        }
        val resources = try {
            SealedSnapshot.open(snapshotPath, limits)
        } catch (exception: InstallException) {
            throw corruptState("snapshot is invalid", exception)
        }
        val manifestBytes = try {
            resources.readBounded(MANIFEST_FILE, limits.maxManifestBytes.toLong())
        } catch (exception: InstallException) {
            throw corruptState("snapshot manifest cannot be read", exception)
        } ?: throw corruptState("snapshot does not contain manifest.json")
        val parsed = try {
            InstallSupport.parseManifest(
                manifestBytes,
                limits,
                allowLegacyFallback = resources.legacyFormat || state.storedSchema == LEGACY_STATE_SCHEMA,
            )
        } catch (exception: InstallException) {
            throw corruptState("stored manifest is invalid", exception)
        }
        val keyBytes = try {
            InstallSupport.validateKey(parsed.manifest.key, limits)
        } catch (exception: InstallException) {
            throw corruptState("stored manifest key is invalid", exception)
        }
        val manifestKeyFingerprint = InstallSupport.fingerprint(keyBytes)
        if ((!state.source.isSigned || keyBytes != null) && manifestKeyFingerprint != state.keyFingerprint) {
            throw corruptState("stored manifest key does not match state")
        }
        if (keyBytes != null && InstallSupport.deriveExtensionId(keyBytes) != extensionId) {
            throw corruptState("stored manifest key does not derive the extension id")
        }
        if (state.source.isSigned) {
            val developer = state.keyFingerprint ?: throw corruptState("missing signed developer fingerprint")
            val derivedId = developer.take(32).map { 'a' + it.digitToInt(16) }.joinToString("")
            if (derivedId != extensionId) throw corruptState("signed developer fingerprint does not derive the extension id")
        }
        val granted = try {
            InstallSupport.validatePermissions(
                parsed.manifest.permissions,
                state.grantedPermissions,
            )
        } catch (exception: InstallException) {
            throw corruptState("stored permissions are invalid", exception)
        }
        val identity = try {
            ExtensionInstallation(extensionId, state.installationId)
        } catch (exception: IllegalArgumentException) {
            throw corruptState("stored installation identity is invalid", exception)
        }

        cleanupOrphans(directory, state.snapshot)
        return InstalledExtension(
            identity = identity,
            manifest = parsed.manifest,
            manifestJson = parsed.manifestJson,
            enabled = state.enabled,
            grantedPermissions = granted,
            generation = state.generation,
            snapshotName = state.snapshot,
            keyFingerprint = state.keyFingerprint,
            source = state.source,
            verifiedRelease = state.verifiedRelease,
            compatibility = parsed.installable,
            resources = resources,
            limits = limits,
        )
    }

    private fun parseState(text: String, directoryName: String): StoredState {
        val element = try {
            STORE_JSON.parseToJsonElement(text)
        } catch (exception: SerializationException) {
            throw corruptState("state.json is not valid JSON", exception)
        } catch (exception: IllegalArgumentException) {
            throw corruptState("state.json is not valid JSON", exception)
        }
        val obj = element as? JsonObject
            ?: throw corruptState("state.json root must be an object")

        val schema = obj.requiredLong("schema")
        if (schema != LEGACY_STATE_SCHEMA && schema != STATE_SCHEMA) {
            throw corruptState("unsupported state schema $schema")
        }
        val extensionId = obj.requiredString("extensionId")
        if (!InstallPaths.isExtensionId(extensionId) || extensionId != directoryName) {
            throw corruptState("state extension id is invalid")
        }
        val installationId = obj.requiredString("installationId")
        if (!InstallPaths.isInstallationId(installationId)) {
            throw corruptState("state installation id is invalid")
        }
        val generation = obj.requiredLong("generation")
        if (generation < 1L) {
            throw corruptState("state generation is invalid")
        }
        val snapshot = obj.requiredString("snapshot")
        if (!InstallPaths.isSnapshotName(snapshot)) {
            throw corruptState("state snapshot name is invalid")
        }
        val enabled = obj.requiredBoolean("enabled")
        val grantedValues = obj.requiredStringArray("grantedPermissions")
        if (grantedValues.size > 64 ||
            grantedValues.distinct().size != grantedValues.size
        ) {
            throw corruptState("state permissions are invalid")
        }
        if (grantedValues.any { it !in InstallSupport.SUPPORTED_PERMISSIONS }) {
            throw corruptState("state permissions are not supported")
        }
        val keyFingerprint = when (val fingerprint = obj["keyFingerprint"]) {
            null, is JsonNull -> null
            is JsonPrimitive -> {
                if (!fingerprint.isString ||
                    !InstallPaths.isKeyFingerprint(fingerprint.content)
                ) {
                    throw corruptState("state key fingerprint is invalid")
                }
                fingerprint.content
            }
            else -> throw corruptState("state key fingerprint has the wrong type")
        }

        val source = if (schema == LEGACY_STATE_SCHEMA) {
            if (obj.keys.any { it in SIGNED_STATE_FIELDS }) throw corruptState("legacy state contains source fields")
            // The legacy installer stored both SAF folders and ZIPs without provenance.
            InstallSource.ZIP
        } else {
            val value = obj.requiredString("source")
            InstallSource.entries.firstOrNull { it.name == value } ?: throw corruptState("unknown installation source")
        }
        val verifiedRelease = if (source.isSigned) {
            val hash = obj.requiredString("packageSha256")
            val publisher = if (source == InstallSource.CHROME_WEB_STORE) obj.requiredString("publisherKeySha256") else null
            if (!InstallPaths.isKeyFingerprint(hash) || keyFingerprint == null ||
                (publisher != null && publisher != Crx3Verifier.STORE_PUBLISHER_SHA256) ||
                (publisher == null && "publisherKeySha256" in obj)
            ) throw corruptState("signed release provenance is invalid")
            VerifiedRelease(hash, publisher)
        } else {
            if ("packageSha256" in obj || "publisherKeySha256" in obj) throw corruptState("unexpected signed release provenance")
            null
        }

        return StoredState(
            extensionId = extensionId,
            installationId = installationId,
            generation = generation,
            enabled = enabled,
            grantedPermissions = grantedValues.toSortedSet(),
            snapshot = snapshot,
            keyFingerprint = keyFingerprint,
            source = source,
            verifiedRelease = verifiedRelease,
            storedSchema = schema,
        )
    }

    private fun writeState(directory: Path, state: StoredState) {
        val bytes = state.toJsonText().toByteArray(Charsets.UTF_8)
        if (bytes.size > limits.maxStateBytes) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "state.json exceeds the ${limits.maxStateBytes} byte limit",
            )
        }
        val temp = try {
            Files.createTempFile(directory, "state-", ".tmp")
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot allocate a state temporary file",
                exception,
            )
        }
        var moved = false
        try {
            FileChannel.open(
                temp,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
                LinkOption.NOFOLLOW_LINKS,
            ).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    channel.write(buffer)
                }
                channel.force(true)
            }
            atomicMove(temp, directory.resolve(STATE_FILE), replace = true)
            moved = true
        } catch (exception: InstallException) {
            throw exception
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot persist installation state",
                exception,
            )
        } finally {
            if (!moved) runCatching { Files.deleteIfExists(temp) }
        }
    }

    private fun readBoundedFile(
        path: Path,
        maxBytes: Long,
        failure: InstallFailure,
    ): ByteArray {
        if (Files.isSymbolicLink(path)) {
            throw InstallException(failure, "file must not be a symbolic link")
        }
        val attributes = try {
            Files.readAttributes(
                path,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (exception: IOException) {
            throw InstallException(failure, "cannot read file attributes", exception)
        }
        if (!attributes.isRegularFile || attributes.size() > maxBytes) {
            throw InstallException(failure, "file is not a regular file or is too large")
        }
        try {
            Files.newInputStream(
                path,
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS,
            ).use { input ->
                val output = ByteArrayOutputStream(minOf(maxBytes, 64L * 1024L).toInt())
                val buffer = ByteArray(8 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) {
                        throw InstallException(failure, "file exceeds the $maxBytes byte limit")
                    }
                    output.write(buffer, 0, read)
                }
                return output.toByteArray()
            }
        } catch (exception: InstallException) {
            throw exception
        } catch (exception: IOException) {
            throw InstallException(failure, "cannot read file", exception)
        } catch (exception: UnsupportedOperationException) {
            throw InstallException(
                InstallFailure.UNSUPPORTED_SOURCE,
                "filesystem does not support no-follow reads",
                exception,
            )
        }
    }

    /**
     * Enforces the store-wide committed-byte cap before moving the staged
     * snapshot into place. The per-package limits bound one installation; this
     * cap bounds the sum of all installations (including 64 maximum-size ones).
     * A failed check leaves the previous revision and the staging file untouched
     * until the caller discards it.
     */
    private fun enforceStoreCapacity(existing: InstalledExtension?, staged: StagedSnapshot) {
        val incoming = try {
            Files.size(staged.path)
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot measure the staged installation snapshot",
                exception,
            )
        }
        val replaced = if (existing != null) {
            val previous = extensionDirectory(existing.id).resolve(existing.snapshotName)
            runCatching { Files.size(previous) }.getOrDefault(0L)
        } else {
            0L
        }
        if (incoming > limits.maxStoreBytes ||
            committedSnapshotBytes() - replaced + incoming > limits.maxStoreBytes
        ) {
            throw InstallException(
                InstallFailure.STORE_QUOTA_EXCEEDED,
                "installation would exceed the ${limits.maxStoreBytes} byte store capacity",
            )
        }
    }

    private fun committedSnapshotBytes(): Long {
        var total = 0L
        try {
            Files.newDirectoryStream(extensionsDir).use { directories ->
                for (directory in directories) {
                    if (!isExtensionDirectory(directory)) continue
                    Files.newDirectoryStream(directory, "snapshot-*.snap").use { snapshots ->
                        for (snapshot in snapshots) {
                            if (Files.isSymbolicLink(snapshot) ||
                                !Files.isRegularFile(snapshot, LinkOption.NOFOLLOW_LINKS)
                            ) {
                                continue
                            }
                            total += Files.size(snapshot)
                        }
                    }
                }
            }
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot measure committed installation snapshots",
                exception,
            )
        }
        return total
    }

    private fun cleanupOrphans(directory: Path, keepSnapshot: String) {
        try {
            Files.newDirectoryStream(directory, "snapshot-*.snap").use { entries ->
                for (entry in entries) {
                    val name = entry.fileName?.toString() ?: continue
                    if (name != keepSnapshot && InstallPaths.isSnapshotName(name)) {
                        runCatching { Files.deleteIfExists(entry) }
                    }
                }
            }
            Files.newDirectoryStream(directory, "state-*.tmp").use { entries ->
                for (entry in entries) {
                    runCatching { Files.deleteIfExists(entry) }
                }
            }
        } catch (_: IOException) {
            // Orphan cleanup is best effort and never affects the active revision.
        } catch (_: UnsupportedOperationException) {
            // Same as above.
        }
    }

    private fun recover() {
        cleanDirectory(tmpDir)
        cleanDirectory(trashDir)
        recoverIncompleteInstalls()
    }

    /**
     * A crash between creating an extension directory and committing
     * `state.json` leaves a directory that is not an installation. With the
     * single-owner constraint, such a directory can be removed on startup.
     * Directories with a state file are left for the normal validation path,
     * even if the state is corrupt.
     */
    private fun recoverIncompleteInstalls() {
        val stream = try {
            Files.newDirectoryStream(extensionsDir)
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot recover installation store",
                exception,
            )
        }
        stream.use { entries ->
            for (entry in entries) {
                val name = entry.fileName?.toString() ?: continue
                if (!InstallPaths.isExtensionId(name)) continue
                if (!isExtensionDirectory(entry)) continue
                if (!Files.exists(
                        entry.resolve(STATE_FILE),
                        LinkOption.NOFOLLOW_LINKS,
                    )
                ) {
                    runCatching { deleteTree(entry) }
                }
            }
        }
    }

    private fun cleanDirectory(directory: Path) {
        val stream = try {
            Files.newDirectoryStream(directory)
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot recover installation store",
                exception,
            )
        }
        stream.use { entries ->
            for (entry in entries) {
                runCatching { deleteTree(entry) }
            }
        }
    }

    private fun deleteTree(path: Path) {
        if (Files.isSymbolicLink(path) ||
            !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
        ) {
            Files.deleteIfExists(path)
            return
        }
        Files.walkFileTree(
            path,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attributes: BasicFileAttributes,
                ): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    directory: Path,
                    exception: IOException?,
                ): FileVisitResult {
                    Files.deleteIfExists(directory)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun randomUnusedExtensionId(): String {
        repeat(16) {
            val candidate = InstallSupport.randomExtensionId()
            if (!Files.exists(
                    extensionDirectory(candidate),
                    LinkOption.NOFOLLOW_LINKS,
                )
            ) {
                return candidate
            }
        }
        throw InstallException(
            InstallFailure.IO,
            "cannot allocate a unique extension id",
        )
    }

    private fun incrementGeneration(generation: Long): Long {
        if (generation >= Long.MAX_VALUE) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "extension generation cannot be incremented",
            )
        }
        return generation + 1L
    }

    /**
     * Numeric component comparison for the validated 1-4 component Chrome
     * version format. Missing trailing components are zero, so `2.0` and
     * `2.0.0` are equal.
     */
    private fun compareVersions(left: String, right: String): Int {
        val leftParts = left.split('.')
        val rightParts = right.split('.')
        for (index in 0 until 4) {
            val leftValue = leftParts.getOrNull(index)?.toIntOrNull() ?: 0
            val rightValue = rightParts.getOrNull(index)?.toIntOrNull() ?: 0
            if (leftValue != rightValue) return leftValue.compareTo(rightValue)
        }
        return 0
    }

    private fun extensionDirectory(extensionId: String): Path =
        extensionsDir.resolve(extensionId)

    private fun isExtensionDirectory(path: Path): Boolean =
        !Files.isSymbolicLink(path) &&
            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

    private fun ensureChildDirectory(base: Path, name: String): Path {
        val directory = base.resolve(name)
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            if (!isExtensionDirectory(directory)) {
                throw InstallException(
                    InstallFailure.INVALID_ROOT,
                    "store child path is not a directory",
                )
            }
        } else {
            try {
                Files.createDirectory(directory)
            } catch (_: FileAlreadyExistsException) {
                if (!isExtensionDirectory(directory)) {
                    throw InstallException(
                        InstallFailure.INVALID_ROOT,
                        "store child path is not a directory",
                    )
                }
            } catch (exception: IOException) {
                throw InstallException(
                    InstallFailure.INVALID_ROOT,
                    "cannot create store runtime directory",
                    exception,
                )
            }
        }
        requirePrivateDirectory(directory)
        return directory
    }

    private fun initializeMarker() {
        val marker = root.resolve(MARKER_FILE)
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            validateMarker(marker)
            return
        }
        try {
            Files.write(
                marker,
                MARKER_CONTENT.toByteArray(Charsets.UTF_8),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
        } catch (_: FileAlreadyExistsException) {
            validateMarker(marker)
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.INVALID_ROOT,
                "cannot create store marker",
                exception,
            )
        }
    }

    private fun validateMarker(marker: Path) {
        val expected = MARKER_CONTENT.toByteArray(Charsets.UTF_8)
        if (Files.isSymbolicLink(marker)) {
            throw InstallException(
                InstallFailure.INVALID_ROOT,
                "store marker must not be a symbolic link",
            )
        }
        val attributes = try {
            Files.readAttributes(
                marker,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.INVALID_ROOT,
                "cannot read store marker",
                exception,
            )
        }
        if (!attributes.isRegularFile || attributes.size() != expected.size.toLong()) {
            throw InstallException(
                InstallFailure.INVALID_ROOT,
                "store marker is invalid",
            )
        }
        val actual = readBoundedFile(
            marker,
            expected.size.toLong(),
            InstallFailure.INVALID_ROOT,
        )
        if (!actual.contentEquals(expected)) {
            throw InstallException(
                InstallFailure.INVALID_ROOT,
                "store root belongs to a different store format",
            )
        }
    }

    private fun requirePrivateDirectory(directory: Path) {
        val view = try {
            Files.getFileAttributeView(
                directory,
                PosixFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (_: UnsupportedOperationException) {
            return
        }
        val permissions = try {
            view?.readAttributes()?.permissions() ?: return
        } catch (_: UnsupportedOperationException) {
            return
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.INVALID_ROOT,
                "cannot read store permissions",
                exception,
            )
        }
        if (PosixFilePermission.GROUP_WRITE in permissions ||
            PosixFilePermission.OTHERS_WRITE in permissions
        ) {
            throw InstallException(
                InstallFailure.INVALID_ROOT,
                "store root must not be writable by group or others",
            )
        }
    }

    private fun atomicMove(source: Path, target: Path, replace: Boolean) {
        val atomicOptions: Array<CopyOption> = if (replace) {
            arrayOf(
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } else {
            arrayOf(StandardCopyOption.ATOMIC_MOVE)
        }
        try {
            Files.move(source, target, *atomicOptions)
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // Fall through to a non-atomic same-filesystem move.
        } catch (_: UnsupportedOperationException) {
            // Same as above.
        }
        if (replace) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        } else {
            Files.move(source, target)
        }
    }

    private fun corruptState(message: String, cause: Throwable? = null): InstallException =
        InstallException(InstallFailure.CORRUPT_STATE, message, cause)

    private data class StoredState(
        val extensionId: String,
        val installationId: String,
        val generation: Long,
        val enabled: Boolean,
        val grantedPermissions: Set<String>,
        val snapshot: String,
        val keyFingerprint: String?,
        val source: InstallSource,
        val verifiedRelease: VerifiedRelease?,
        /**
         * Schema read from disk. New states always persist [STATE_SCHEMA]; this
         * value only controls the legacy read fallback in [loadDirectory].
         */
        val storedSchema: Long = STATE_SCHEMA,
    ) {
        fun toJsonText(): String = buildJsonObject {
            put("schema", STATE_SCHEMA)
            put("source", source.name)
            if (verifiedRelease != null) {
                put("packageSha256", verifiedRelease.packageSha256)
                verifiedRelease.publisherKeySha256?.let { put("publisherKeySha256", it) }
            }
            put("extensionId", extensionId)
            put("installationId", installationId)
            put("generation", generation)
            put("enabled", enabled)
            put(
                "grantedPermissions",
                buildJsonArray {
                    for (permission in grantedPermissions.sorted()) {
                        add(permission)
                    }
                },
            )
            put("snapshot", snapshot)
            if (keyFingerprint == null) {
                put("keyFingerprint", JsonNull)
            } else {
                put("keyFingerprint", keyFingerprint)
            }
        }.toString()
    }

    private companion object {
        const val LEGACY_STATE_SCHEMA = 1L
        const val STATE_SCHEMA = 2L
        val SIGNED_STATE_FIELDS = setOf("source", "packageSha256", "publisherKeySha256")
        const val MARKER_FILE = ".cem-install-store"
        const val MARKER_CONTENT = "CEM-INSTALL-STORE 1\n"
        const val STATE_FILE = "state.json"
        const val MANIFEST_FILE = "manifest.json"

        val STORE_JSON = Json {
            isLenient = false
            allowComments = false
            allowTrailingComma = false
            allowSpecialFloatingPointValues = false
        }
    }
}

private fun JsonObject.requiredString(name: String): String {
    val element = this[name] ?: throw corruptField(name, "is missing")
    val primitive = element as? JsonPrimitive ?: throw corruptField(name, "has the wrong type")
    if (!primitive.isString) throw corruptField(name, "has the wrong type")
    return primitive.content
}

private fun JsonObject.requiredLong(name: String): Long {
    val element = this[name] ?: throw corruptField(name, "is missing")
    val primitive = element as? JsonPrimitive ?: throw corruptField(name, "has the wrong type")
    if (primitive.isString) throw corruptField(name, "has the wrong type")
    return primitive.longOrNull ?: throw corruptField(name, "has the wrong type")
}

private fun JsonObject.requiredBoolean(name: String): Boolean {
    val element = this[name] ?: throw corruptField(name, "is missing")
    val primitive = element as? JsonPrimitive ?: throw corruptField(name, "has the wrong type")
    if (primitive.isString) throw corruptField(name, "has the wrong type")
    return primitive.booleanOrNull ?: throw corruptField(name, "has the wrong type")
}

private fun JsonObject.requiredStringArray(name: String): List<String> {
    val element: JsonElement = this[name] ?: throw corruptField(name, "is missing")
    val array = element as? JsonArray ?: throw corruptField(name, "has the wrong type")
    val values = ArrayList<String>(array.size)
    for (item in array) {
        val primitive = item as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw corruptField(name, "contains a non-string value")
        }
        values += primitive.content
    }
    return values
}

private fun corruptField(name: String, detail: String): InstallException =
    InstallException(
        InstallFailure.CORRUPT_STATE,
        "state field '$name' $detail",
    )
