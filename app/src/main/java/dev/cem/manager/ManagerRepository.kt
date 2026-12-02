package dev.cem.manager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.CapabilityDecision
import dev.cem.contract.CapabilityRecord
import dev.cem.contract.CapabilityRegistry
import dev.cem.contract.CapabilityRequirement
import dev.cem.contract.HostCapability
import dev.cem.runtime.ExtensionRuntime
import dev.cem.runtime.manifest.RunAt
import dev.cem.runtime.install.ExtensionDisplayMetadata
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallSource
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.install.ResourceSnapshot
import dev.cem.runtime.install.crx.ChromeWebStore
import dev.cem.runtime.manifest.ExtensionManifest
import dev.cem.runtime.manifest.InstallableManifest
import dev.cem.runtime.storage.LocalStorage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal data class ManagedExtension(
    val id: String,
    val name: String,
    val version: String,
    val manifestVersion: Int,
    val enabled: Boolean,
    val requestedPermissions: Set<String>,
    val grantedPermissions: Set<String>,
    val matches: List<String>,
    val excludeMatches: List<String>,
    val timings: List<String>,
    val icon: Bitmap?,
    val revision: String,
    val source: InstallSource,
    val declaredHosts: List<String> = emptyList(),
    val compatibilityGaps: List<String> = emptyList(),
)

internal data class ImportPreview(
    val token: String,
    val name: String,
    val version: String,
    val manifestVersion: Int,
    val requestedPermissions: Set<String>,
    val matches: List<String>,
    val excludeMatches: List<String>,
    val timings: List<String>,
    val updateId: String?,
    val icon: Bitmap?,
    val source: InstallSource,
    val extensionId: String?,
    val existingGrants: Set<String>,
    val unavailablePermissions: List<String> = emptyList(),
    val optionalPermissions: List<String> = emptyList(),
    val declaredHosts: List<String> = emptyList(),
    val compatibilityGaps: List<String> = emptyList(),
    val description: String? = null,
)

internal data class HostStatus(
    val apiVersion: Int,
    val chromeVersion: String,
    val chromeVersionCode: Long,
    val split: String,
    val adapter: String,
    val menu: String,
    val lastError: String?,
)

/** One owner in the CEM app process. Installs, consent, storage and uninstall never run in Chrome. */
internal class ManagerRepository private constructor(private val app: Context) {
    private val limits = InstallLimits()
    private val operations = Mutex()
    private val importSlot = Mutex()
    private val store by lazy { InstallationStore(Files.createDirectories(File(app.noBackupFilesDir, "extensions-v1").toPath()), limits) }
    private val storage by lazy { LocalStorage(Files.createDirectories(File(app.noBackupFilesDir, "local-storage-v1").toPath())) }
    // Share the existing installation and storage owner. No production Chrome timing is verified.
    private val runtime by lazy { ExtensionRuntime(store, storage, verifiedTimings = emptySet()) }
    private val runtimeExecutionLock = Any()
    @Volatile private var runtimeExecutionBridge: RuntimeExecutionBridge? = null
    private val staging by lazy {
        File(app.cacheDir, "cem-import").also { directory ->
            Files.createDirectories(directory.toPath())
            directory.listFiles()?.forEach { it.delete() }
        }
    }
    private val mutableExtensions = MutableStateFlow<List<ManagedExtension>>(emptyList())
    private val mutableHost = MutableStateFlow<HostStatus?>(null)
    private val mutableError = MutableStateFlow<String?>(null)
    private val capabilityRegistry = CapabilityRegistry.localPlatform
    val extensions = mutableExtensions.asStateFlow()
    val host = mutableHost.asStateFlow()
    val error = mutableError.asStateFlow()
    @Volatile private var loaded = false
    private var pending: Pending? = null

    fun enabledCountIfLoaded(): Int? = if (loaded) extensions.value.count { it.enabled } else null

    suspend fun refresh() { if (!loaded) write { ensureLoaded() } }

    suspend fun prepare(uri: Uri, isDirectory: Boolean, updateId: String? = null): ImportPreview =
        prepareImport(updateId) { _, checkCancelled ->
            val file = File.createTempFile("pending-", ".archive", staging)
            try {
                file.outputStream().buffered().use {
                    SafStaging(app.contentResolver, limits).stage(uri, isDirectory, it, checkCancelled)
                }
                checkCancelled()
                file.inputStream().use { store.prepareLocal(it, isDirectory) }
            } finally {
                file.delete()
            }
        }

    suspend fun prepareStore(
        reference: String,
        updateId: String? = null,
        token: String = UUID.randomUUID().toString(),
    ): ImportPreview =
        prepareImport(updateId, token) { previous, checkCancelled ->
            val id = ChromeWebStore.parseReference(reference)
            if (previous != null && (previous.id != id || previous.source != InstallSource.CHROME_WEB_STORE)) {
                throw ManagerFailure("RELEASE_IDENTITY_MISMATCH")
            }
            ChromeWebStore.openPackage(id, previous?.manifest?.version?.text, installedChromeVersion()).use { input ->
                checkCancelled()
                store.prepareCrx(input, expectedStoreId = id)
            }
        }

    @Suppress("DEPRECATION")
    private fun installedChromeVersion(): String? = try {
        app.packageManager.getPackageInfo(HostProtocol.CHROME, 0).versionName
    } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
        null
    }

    private suspend fun prepareImport(
        updateId: String?,
        token: String = UUID.randomUUID().toString(),
        prepare: (InstalledExtension?, () -> Unit) -> InstallationStore.Prepared,
    ): ImportPreview {
        if (!importSlot.tryLock()) throw ManagerFailure("IMPORT_BUSY")
        try {
            val previous = write {
                pending?.prepared?.discard()
                pending = null
                updateId?.let(store::get)
            }
            val prepared = try {
                withTimeout(IMPORT_TIMEOUT_MS) {
                    val task = currentCoroutineContext()
                    runInterruptible(Dispatchers.IO) { prepare(previous, task::ensureActive) }
                }
            } catch (_: TimeoutCancellationException) {
                throw ManagerFailure("IMPORT_TIMEOUT")
            }
            return try {
                write {
                    if (previous != null) {
                        requireCurrent(previous.identity, previous.generation)
                        store.checkPreparedUpdate(prepared, previous)
                    }
                    val manifest = prepared.manifest
                    val display = ExtensionDisplayMetadata.resolve(prepared.compatibility.rawManifest, prepared.resources, displayLocale())
                    val preview = ImportPreview(
                        token, display.name, manifest.version.text, manifest.manifestVersion, manifest.permissions,
                        manifest.patterns(), manifest.patterns(excluded = true), manifest.timings(),
                        updateId, readIcon(manifest, prepared.resources), prepared.source, prepared.extensionId,
                        previous?.grantedPermissions.orEmpty(),
                        unavailablePermissions = (prepared.compatibility.permissions - manifest.permissions).sorted(),
                        optionalPermissions = prepared.compatibility.optionalPermissions.sorted(),
                        declaredHosts = prepared.compatibility.declaredHostPatterns(),
                        compatibilityGaps = prepared.compatibility.compatibilityLabels(),
                        description = display.description,
                    )
                    pending = Pending(token, prepared, previous?.identity, previous?.generation, SystemClock.elapsedRealtime())
                    preview
                }
            } catch (error: Throwable) {
                prepared.discard()
                throw error
            }
        } catch (exception: Exception) {
            if (exception !is CancellationException && !isNoUpdate(exception)) {
                mutableError.value = managerErrorCode(exception)
            }
            throw exception
        } finally {
            importSlot.unlock()
        }
    }

    suspend fun confirm(token: String, grants: Set<String>) = write {
        val draft = pending?.takeIf { it.token == token } ?: throw ManagerFailure("IMPORT_PREVIEW_EXPIRED")
        pending = null
        try {
            if (SystemClock.elapsedRealtime() - draft.createdAt >= PREVIEW_LIFETIME_MS) {
                throw ManagerFailure("IMPORT_PREVIEW_EXPIRED")
            }
            ensureLoaded()
            val identity = draft.updateIdentity
            if (identity != null) requireCurrent(identity, checkNotNull(draft.updateGeneration))
            if (identity == null && extensions.value.size >= MAX_INSTALLS) throw ManagerFailure("INSTALL_LIMIT")
            publish(runtime.installPrepared(draft.prepared, grants, identity?.extensionId).summary())
        } catch (error: Throwable) {
            draft.prepared.discard()
            throw error
        }
    }

    suspend fun cancel(token: String) = write {
        val current = pending
        if (current?.token == token) {
            pending = null
            current.prepared.discard()
        }
    }

    suspend fun setEnabled(id: String, enabled: Boolean, expectedRevision: String? = null) = write {
        ensureLoaded()
        checkRevision(id, expectedRevision)
        publish(runtime.setEnabled(id, enabled).summary())
    }

    suspend fun uninstall(id: String, expectedRevision: String? = null) = write {
        ensureLoaded()
        checkRevision(id, expectedRevision)
        publish(runtime.setEnabled(id, false).summary())
        runtime.uninstall(id)
        mutableExtensions.value = extensions.value.filterNot { it.id == id }
    }

    suspend fun revokeStorage(id: String, expectedRevision: String? = null) = write {
        ensureLoaded()
        checkRevision(id, expectedRevision)
        publish(runtime.revokeStorage(id).summary())
    }

    private fun requireCurrent(identity: ExtensionInstallation, generation: Long) {
        val current = store.get(identity.extensionId)
        if (current.identity != identity || current.generation != generation) {
            throw ManagerFailure("UPDATE_TARGET_CHANGED")
        }
    }

    private fun checkRevision(id: String, expected: String?) {
        if (expected != null && extensions.value.firstOrNull { it.id == id }?.revision != expected) {
            throw ManagerFailure("INSTALLATION_CHANGED")
        }
    }

    // Only HostProvider's authenticated, process-lifetime session coordinator may call these.
    fun reportHost(status: HostStatus?) { mutableHost.value = status }

    fun capabilityDecision(requirements: Collection<CapabilityRequirement>): CapabilityDecision =
        capabilityRegistry.negotiate(requirements)

    fun capabilities(): Map<HostCapability, CapabilityRecord> = capabilityRegistry.snapshot()

    suspend fun openRuntimeDocument(
        session: String, profile: String, frame: String, document: String, url: String,
        mainFrame: Boolean, offTheRecord: Boolean,
    ) = write {
        executionBridge().openDocument(session, profile, frame, document, url, mainFrame, offTheRecord)
    }

    suspend fun runtimePhase(
        session: String,
        profile: String,
        frame: String,
        document: String,
        timing: String,
    ): ExecutionPhase = write { executionBridge().phase(session, profile, frame, document, timing) }

    suspend fun bindRuntimeEndpoint(endpoint: String, context: String): Boolean =
        write { executionBridge().bind(endpoint, context) }

    suspend fun dispatchRuntimeRequest(endpoint: String, context: String, request: String): ExecutionReply =
        write { executionBridge().dispatch(endpoint, context, request) }

    suspend fun closeRuntimeDocument(session: String, profile: String, frame: String, document: String) = write {
        runtimeExecutionBridge?.closeDocument(session, profile, frame, document)
    }

    suspend fun closeRuntimeSession(session: String) = write {
        runtimeExecutionBridge?.closeSession(session)
    }

    suspend fun closeRuntimeExecution() = write {
        synchronized(runtimeExecutionLock) {
            runtimeExecutionBridge?.close()
            runtimeExecutionBridge = null
        }
    }

    private fun executionBridge(): RuntimeExecutionBridge = synchronized(runtimeExecutionLock) {
        // An observed Profile key is session-scoped. Never assign it the old shared storage
        // partition or make it persistent without a verified stable-profile resolver.
        runtimeExecutionBridge ?: RuntimeExecutionBridge(runtime) {
            throw RuntimeExecutionFailure("PROFILE_PARTITION_UNVERIFIED")
        }.also { runtimeExecutionBridge = it }
    }

    private fun ensureLoaded() {
        if (!loaded) {
            val summaries = store.summarize { it.summary() }
            mutableExtensions.value = summaries
            loaded = true
        }
    }

    private fun publish(extension: ManagedExtension) {
        mutableExtensions.value = (extensions.value.filterNot { it.id == extension.id } + extension).sortedBy { it.id }
    }

    private fun displayLocale(): Locale = app.resources.configuration.locales[0] ?: Locale.ENGLISH

    private fun InstalledExtension.summary(): ManagedExtension {
        val display = ExtensionDisplayMetadata.resolve(manifestJson, resources, displayLocale())
        return ManagedExtension(
            id, display.name, manifest.version.text, manifest.manifestVersion, enabled,
            compatibility?.permissions?.toSet() ?: manifest.permissions,
            grantedPermissions, manifest.patterns(), manifest.patterns(excluded = true), manifest.timings(), readIcon(manifest, resources),
            "${identity.installationId}:$generation", source,
            declaredHosts = compatibility?.declaredHostPatterns().orEmpty(),
            compatibilityGaps = compatibility?.compatibilityLabels().orEmpty(),
        )
    }

    private suspend fun <T> write(action: () -> T): T = withContext(Dispatchers.IO) {
        operations.withLock {
            try {
                action()
            } catch (exception: Exception) {
                if (exception !is CancellationException) mutableError.value = managerErrorCode(exception)
                throw exception
            }
        }
    }

    private data class Pending(
        val token: String, val prepared: InstallationStore.Prepared,
        val updateIdentity: ExtensionInstallation?, val updateGeneration: Long?, val createdAt: Long,
    )

    companion object {
        const val MAX_INSTALLS = 64
        private const val IMPORT_TIMEOUT_MS = 90_000L
        const val PREVIEW_LIFETIME_MS = 5 * 60_000L
        @Volatile private var instance: ManagerRepository? = null

        fun get(context: Context): ManagerRepository = instance ?: synchronized(this) {
            instance ?: ManagerRepository(context.applicationContext).also { instance = it }
        }
    }
}

private fun isNoUpdate(error: Exception): Boolean = error is InstallException &&
    (error.failure == InstallFailure.STORE_NO_UPDATE || error.failure == InstallFailure.VERSION_NOT_NEWER)

internal class ManagerFailure(val code: String) : IOException(code)
internal fun managerErrorCode(error: Exception): String = when (error) {
    is ManagerFailure -> error.code
    is RuntimeExecutionFailure -> error.code
    is InstallException -> (error.failure.name + error.manifestIssues.firstOrNull()?.let { ":${it.code.name}" }.orEmpty())
    is SecurityException -> "ACCESS_DENIED"
    is IOException -> "IO"
    else -> "INTERNAL_ERROR"
}

private fun ExtensionManifest.patterns(excluded: Boolean = false) =
    contentScripts.flatMap { if (excluded) it.excludeMatches else it.matches }.map { it.source }.distinct()

private fun ExtensionManifest.timings() = contentScripts.map { it.runAt.wireName }.distinct()

private fun InstallableManifest.declaredHostPatterns(): List<String> =
    (hostPermissions + optionalHostPermissions).distinct().sorted()

private fun InstallableManifest.compatibilityLabels(): List<String> =
    unsupported.map { it.name }.distinct().sorted()

private const val ICON_EDGE = 64
private const val ICON_MAX_BYTES = 256L * 1024L
private val PNG_MAGIC = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

private fun readIcon(manifest: ExtensionManifest, resources: ResourceSnapshot): Bitmap? {
    for ((_, path) in manifest.icons.entries.sortedBy { kotlin.math.abs(it.key - ICON_EDGE) }) {
        val bytes = resources.readBounded(path, ICON_MAX_BYTES) ?: continue
        if (bytes.size < PNG_MAGIC.size || !bytes.copyOf(PNG_MAGIC.size).contentEquals(PNG_MAGIC)) continue
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth !in 1..512 || options.outHeight !in 1..512 || options.outMimeType != "image/png") continue
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > ICON_EDGE) options.inSampleSize *= 2
        options.inJustDecodeBounds = false
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: continue
        return bitmap
    }
    return null
}
