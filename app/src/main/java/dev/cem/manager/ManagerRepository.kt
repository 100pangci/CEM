package dev.cem.manager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import dev.cem.probe.BuildConfig
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.CapabilityDecision
import dev.cem.contract.CapabilityMode
import dev.cem.contract.CapabilityRecord
import dev.cem.contract.CapabilityRegistry
import dev.cem.contract.CapabilityRequirement
import dev.cem.contract.HostCapability
import dev.cem.contract.ProfileKey
import dev.cem.network.dnr.DnrExtensionService
import dev.cem.network.dnr.DnrPersistence
import dev.cem.network.dnr.dnrAuthority
import dev.cem.runtime.ExtensionRuntime
import dev.cem.runtime.api.RuntimeApiModule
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
import dev.cem.runtime.install.crx.StoreUpdateRunSummary
import dev.cem.runtime.install.crx.StoreUpdateService
import dev.cem.runtime.manifest.ExtensionManifest
import dev.cem.runtime.manifest.InstallableManifest
import dev.cem.runtime.pages.ExtensionPageDeclarationResult
import dev.cem.runtime.pages.ExtensionPageHost
import dev.cem.runtime.pages.ExtensionPageKind
import dev.cem.runtime.pages.ExtensionPageManager
import dev.cem.runtime.pages.ExtensionPageManifest
import dev.cem.runtime.pages.ExtensionPageOpenResult
import dev.cem.runtime.pages.ExtensionPageRequest
import dev.cem.runtime.pages.ExtensionPageHostPolicy
import dev.cem.runtime.pages.ExtensionPageAvailabilityResult
import dev.cem.runtime.pages.extensionPageManager
import dev.cem.runtime.platform.UnavailableWorkerBackend
import dev.cem.runtime.platform.WorkerPlatform
import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.storage.StorageService
import dev.cem.runtime.scripting.UserScriptsPersistence
import dev.cem.runtime.scripting.UserScriptsRegistry
import dev.cem.runtime.scripting.userScriptsAccess
import dev.cem.runtime.worker.InstalledWorkerSourceResolver
import dev.cem.runtime.worker.WorkerDispatchResult
import dev.cem.runtime.worker.isolated.IsolatedQuickJsWorkerBackend
import dev.cem.runtime.worker.WorkerLimits
import dev.cem.runtime.worker.WorkerEvent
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
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonObject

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
    /** Permissions this runtime can actually execute and therefore allow the UI to grant. */
    val executablePermissions: List<String> = emptyList(),
    /** Permissions declared as `optional_permissions`. Not grantable by this slice. */
    val optionalPermissions: List<String> = emptyList(),
    /** Declared permissions the current runtime cannot execute. */
    val unavailablePermissions: List<String> = emptyList(),
    /** Declared popup/options page entry points from the validated manifest. */
    val declaredPageKinds: Set<ExtensionPageKind> = emptySet(),
    /** Page kinds whose current CEM host policy allows opening. */
    val pageKinds: Set<ExtensionPageKind> = emptySet(),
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
    /** Evidence level reported by the host resolver: VERIFIED, AUDITED or NONE. */
    val adapterEvidence: String = "NONE",
    /** Independent resolver states keyed by `host`, `menu` and `execution`. */
    val adapterStates: Map<String, String> = emptyMap(),
    /** Whether this resolve used the process build cache: MISS, HIT or BYPASS. */
    val cacheState: String = "BYPASS",
    /**
     * Bounded per-anchor structural report for an adapted build (`id=evidence/failure/candidates`
     * lines). Empty unless this process ran the adaptive engine. Contains no user data.
     */
    val anchorDiagnostics: String = "",
)

/** One owner in the CEM app process. Installs, consent, storage and uninstall never run in Chrome. */
internal class ManagerRepository private constructor(private val app: Context) {
    private val limits = InstallLimits()
    private val operations = Mutex()
    private val importSlot = Mutex()
    private val store by lazy { InstallationStore(Files.createDirectories(File(app.noBackupFilesDir, "extensions-v1").toPath()), limits) }
    private val dnrService by lazy {
        DnrExtensionService(
            persistence = DnrPersistence(Files.createDirectories(File(app.noBackupFilesDir, "dnr-v1").toPath())),
            access = { extensionId ->
                try {
                    store.get(extensionId).dnrAuthority()
                } catch (_: Exception) {
                    null
                }
            },
        )
    }
    private val storage by lazy { LocalStorage(Files.createDirectories(File(app.noBackupFilesDir, "local-storage-v1").toPath())) }
    private val userScripts by lazy {
        UserScriptsRegistry(
            UserScriptsPersistence(Files.createDirectories(File(app.noBackupFilesDir, "user-scripts-v1").toPath())),
            access = { extensionId ->
            try {
                store.get(extensionId).userScriptsAccess()
            } catch (_: Exception) {
                null
            }
            },
        )
    }
    private val workerSources by lazy { InstalledWorkerSourceResolver(store) }
    // QuickJS remains opt-in. When enabled, untrusted code runs only in the permissionless
    // isolatedProcess service; the owner process passes a bounded snapshot, never a file path.
    private val runtimeHolder = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val backend = if (BuildConfig.CEM_QUICKJS_WORKER) {
            IsolatedQuickJsWorkerBackend(app.applicationContext, workerSources)
        } else {
            UnavailableWorkerBackend
        }
        ExtensionRuntime(
            store,
            storage,
            // The module lab reports phases from Chrome's own document lifecycle callbacks. Other
            // builds keep every timing unverified and therefore schedule nothing.
            verifiedTimings = if (BuildConfig.CHROME_EXEC_LAB) RunAt.entries.toSet() else emptySet(),
            platform = WorkerPlatform(
                backend = backend,
                sourcePreparer = workerSources.takeIf { BuildConfig.CEM_QUICKJS_WORKER },
                limits = if (BuildConfig.CEM_QUICKJS_WORKER) WorkerLimits(maxWorkers = 4) else WorkerLimits(),
            ),
            apis = RuntimeApiModule(
                storage = StorageService(storage),
                userScripts = userScripts,
                dnr = dnrService,
            ),
        )
    }
    private val runtime by runtimeHolder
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
    private val capabilityRegistry =
        if (BuildConfig.CHROME_EXEC_LAB) CapabilityRegistry.chromeExecLab else CapabilityRegistry.localPlatform
    val extensions = mutableExtensions.asStateFlow()
    val host = mutableHost.asStateFlow()
    val error = mutableError.asStateFlow()
    @Volatile private var loaded = false
    private var pending: Pending? = null
    /** Production entry opens installed popup/options documents in a script-disabled static host. */
    private val pagePolicy = ExtensionPageHostPolicy.productionStaticPages
    private val pages by lazy {
        extensionPageManager(
            { id -> try { store.get(id) } catch (_: Exception) { null } },
            pagePolicy,
        )
    }
    private var storeUpdateAfterId: String? = null

    fun enabledCountIfLoaded(): Int? = if (loaded) extensions.value.count { it.enabled } else null

    suspend fun refresh() { if (!loaded) write { ensureLoaded() } }

    suspend fun backupInstallations(uri: Uri) = write {
        val output = app.contentResolver.openOutputStream(uri, "wt") ?: throw ManagerFailure("BACKUP_OPEN_FAILED")
        output.use(store::backupTo)
    }

    suspend fun restoreInstallations(uri: Uri): Int = write {
        if (pending != null) throw ManagerFailure("IMPORT_BUSY")
        ensureLoaded()
        if (extensions.value.isNotEmpty()) throw ManagerFailure("BACKUP_DESTINATION_NOT_EMPTY")
        val input = app.contentResolver.openInputStream(uri) ?: throw ManagerFailure("BACKUP_OPEN_FAILED")
        val restored = input.use(runtime::restoreInstallations)
        mutableExtensions.value = restored.map { it.summary() }.sortedBy { it.id }
        restored.size
    }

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
            val committed = runtime.installPrepared(draft.prepared, grants, identity?.extensionId)
            if (identity != null) pageManager().revokeExtension(identity.extensionId)
            publish(committed.summary())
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
        val updated = runtime.setEnabled(id, enabled)
        if (!enabled) pageManager().revokeExtension(id)
        publish(updated.summary())
    }

    suspend fun uninstall(id: String, expectedRevision: String? = null) = write {
        ensureLoaded()
        checkRevision(id, expectedRevision)
        publish(runtime.setEnabled(id, false).summary())
        pageManager().revokeExtension(id)
        runtime.uninstall(id)
        mutableExtensions.value = extensions.value.filterNot { it.id == id }
    }

    suspend fun revokeStorage(id: String, expectedRevision: String? = null) = write {
        ensureLoaded()
        checkRevision(id, expectedRevision)
        val current = store.get(id)
        val updated = runtime.revokeStorage(id)
        if ("storage" in current.grantedPermissions && updated.generation != current.generation) {
            pageManager().revokeExtension(id)
        }
        publish(updated.summary())
    }

    /**
     * Replaces the granted executable permissions for one installation.
     *
     * [grants] must be a subset of the installation's executable manifest permissions; the store
     * rejects anything else. A change increments the install generation, revokes old leases and
     * endpoints, and preserves extension storage.
     */
    suspend fun setGrantedPermissions(
        id: String,
        grants: Set<String>,
        expectedRevision: String? = null,
    ) = write {
        ensureLoaded()
        checkRevision(id, expectedRevision)
        val previous = store.get(id)
        val updated = runtime.setGrantedPermissions(id, grants)
        if (previous.grantedPermissions != updated.grantedPermissions) pageManager().revokeExtension(id)
        publish(updated.summary())
    }

    /**
     * Opens one declared extension page through the process-level page host.
     *
     * Returns the page host's typed result instead of throwing so the UI can distinguish
     * `PAGE_NOT_DECLARED`, `DISABLED`, `INSTALLATION_CHANGED` and resource failures. This never
     * grants permissions, creates an `ExecutionScope` or exposes a privileged JS bridge.
     */
    suspend fun openExtensionPage(
        id: String,
        kind: ExtensionPageKind,
        expectedRevision: String? = null,
        profile: ProfileKey = ProfileKey(APP_PAGE_PROFILE, false),
    ): ExtensionPageOpenResult = write {
        ensureLoaded()
        checkRevision(id, expectedRevision)
        val manager = pageManager()
        when (val availability = manager.availability(id, profile)) {
            is ExtensionPageAvailabilityResult.Rejected ->
                ExtensionPageOpenResult.Rejected(availability.reason, availability.detail)
            is ExtensionPageAvailabilityResult.Found -> manager.open(ExtensionPageRequest(id, kind, profile))
        }
    }

    /**
     * Dispatches one already-authenticated host event to the current background worker.
     * Returns the worker dispatch status name (`ACCEPTED` or a rejection reason).
     */
    suspend fun dispatchBackgroundEvent(
        id: String,
        profileId: String,
        eventName: String,
        payload: String,
    ): String = write {
        ensureLoaded()
        when (
            val result = runtime.dispatchBackgroundEvent(
                id,
                ProfileKey(profileId),
                WorkerEvent(eventName, payload),
            )
        ) {
            is WorkerDispatchResult.Accepted -> "ACCEPTED"
            is WorkerDispatchResult.Rejected -> result.reason.name
        }
    }

    /**
     * One bounded automatic store-update pass.
     *
     * Only official Chrome Web Store installations are considered. Network checks and CRX
     * verification run outside [write]; commits run inside it through [StoreUpdateService], which
     * revalidates the installation generation. Updates that declare new API, optional, host or
     * script authority are staged, counted and discarded for explicit user review; they are never
     * auto-approved. A pending interactive preview or a concurrently running import/pass makes the
     * tick report `busy` without disturbing the preview.
     */
    suspend fun tickStoreUpdates(): StoreUpdateRunSummary {
        if (!importSlot.tryLock()) return StoreUpdateRunSummary(busy = true)
        try {
            val candidates = write {
                ensureLoaded()
                pending?.let { draft ->
                    if (SystemClock.elapsedRealtime() - draft.createdAt >= PREVIEW_LIFETIME_MS) {
                        pending = null
                        draft.prepared.discard()
                    }
                }
                if (pending != null) {
                    null
                } else {
                    val eligible = store.list()
                        .filter { it.source == InstallSource.CHROME_WEB_STORE }
                        .sortedBy { it.id }
                    val start = storeUpdateAfterId?.let { cursor ->
                        eligible.indexOfFirst { it.id > cursor }.takeIf { it >= 0 }
                    } ?: 0
                    val ordered = eligible.drop(start) + eligible.take(start)
                    ordered.take(MAX_STORE_UPDATES_PER_RUN).also { selected ->
                        selected.lastOrNull()?.id?.let { storeUpdateAfterId = it }
                    }
                }
            } ?: return StoreUpdateRunSummary(busy = true)
            if (candidates.isEmpty()) return StoreUpdateRunSummary()

            val service = StoreUpdateService(
                store,
                { prepared, grants, updateId ->
                    runtime.installPrepared(prepared, grants, updateId).also {
                        pageManager().revokeExtension(updateId)
                    }
                },
                ::installedChromeVersion,
            )
            var checked = 0
            var updated = 0
            var needsApproval = 0
            var failed = 0
            for (installed in candidates) {
                checked += 1
                when (val check = checkStoreUpdate(service, installed)) {
                    StoreCheck.NoUpdate -> Unit
                    StoreCheck.Failed -> failed += 1
                    is StoreCheck.Available -> {
                        val update = check.update
                        var committed = false
                        try {
                            if (update.requiresPermissionApproval) {
                                needsApproval += 1
                                continue
                            }
                            write {
                                publish(service.commit(update).summary())
                            }
                            committed = true
                            updated += 1
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failed += 1
                        } finally {
                            if (!committed) update.discard()
                        }
                    }
                }
            }
            return StoreUpdateRunSummary(
                checked = checked,
                updated = updated,
                needsApproval = needsApproval,
                failed = failed,
            )
        } finally {
            importSlot.unlock()
        }
    }

    private sealed interface StoreCheck {
        data object NoUpdate : StoreCheck
        data object Failed : StoreCheck
        data class Available(val update: StoreUpdateService.Update) : StoreCheck
    }

    /**
     * Bounded, cancellation-safe store check. A timeout or interrupt aborts the blocking check and
     * discards any preview that raced past cancellation.
     */
    private suspend fun checkStoreUpdate(
        service: StoreUpdateService,
        installed: InstalledExtension,
    ): StoreCheck {
        val holder = AtomicReference<StoreUpdateService.Update?>()
        val abandoned = AtomicBoolean(false)
        fun abandonPreview() {
            abandoned.set(true)
            holder.getAndSet(null)?.discard()
        }
        return try {
            val completed = withTimeoutOrNull(STORE_UPDATE_PACKAGE_TIMEOUT_MS) {
                val update = runInterruptible(Dispatchers.IO) {
                    service.check(installed).also { completedUpdate ->
                        if (completedUpdate != null) {
                            if (abandoned.get()) {
                                completedUpdate.discard()
                            } else {
                                holder.set(completedUpdate)
                                if (abandoned.get()) holder.getAndSet(null)?.discard()
                            }
                        }
                    }
                }
                update to Unit
            }
            if (completed == null) {
                abandonPreview()
                StoreCheck.Failed
            } else {
                completed.first?.let(StoreCheck::Available) ?: StoreCheck.NoUpdate
            }
        } catch (cancelled: CancellationException) {
            abandonPreview()
            throw cancelled
        } catch (_: Exception) {
            abandonPreview()
            StoreCheck.Failed
        }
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
        capabilityRegistry.negotiate(
            // The lab registry only ever records EXPERIMENTAL capabilities; asking for them in
            // production mode would fail every gate even though the debug host implements them.
            if (BuildConfig.CHROME_EXEC_LAB) requirements.map { it.copy(mode = CapabilityMode.EXPERIMENTAL) }
            else requirements,
        )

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

    suspend fun listenRuntimeMessages(endpoint: String, context: String, enabled: Boolean): Boolean =
        write { executionBridge().listenForMessages(endpoint, context, enabled) }

    suspend fun listenRuntimePorts(endpoint: String, context: String, enabled: Boolean): Boolean =
        write { executionBridge().listenForPorts(endpoint, context, enabled) }

    suspend fun sendRuntimeMessage(endpoint: String, context: String, request: String): ExecutionMessageSend =
        write { executionBridge().sendMessage(endpoint, context, request) }

    suspend fun respondRuntimeMessage(
        endpoint: String,
        context: String,
        requestToken: String,
        response: String,
    ): Boolean = write { executionBridge().respondToMessage(endpoint, context, requestToken, response) }

    suspend fun runtimeMessageWithoutResponse(endpoint: String, context: String, requestToken: String): Boolean =
        write { executionBridge().messageWithoutResponse(endpoint, context, requestToken) }

    suspend fun connectRuntimePort(
        origin: String,
        context: String,
        target: String,
        name: String,
    ): ExecutionPortOpen = write { executionBridge().connectPort(origin, context, target, name) }

    suspend fun postRuntimePort(
        endpoint: String,
        context: String,
        portToken: String,
        message: String,
    ): Boolean = write { executionBridge().postPortMessage(endpoint, context, portToken, message) }

    suspend fun disconnectRuntimePort(endpoint: String, context: String, portToken: String): Boolean =
        write { executionBridge().disconnectPort(endpoint, context, portToken) }

    suspend fun drainRuntimeEvents(endpoint: String, context: String): List<ExecutionEvent> =
        write { executionBridge().drainEvents(endpoint, context) }

    suspend fun closeRuntimeExecution() = write {
        synchronized(runtimeExecutionLock) {
            runtimeExecutionBridge?.close()
            runtimeExecutionBridge = null
            // The Chrome binder is gone: every host session, endpoint, message peer and worker
            // realm must die, but installed extensions and their storage stay intact.
            if (runtimeHolder.isInitialized()) runtime.closeHostState()
        }
    }

    private fun executionBridge(): RuntimeExecutionBridge = synchronized(runtimeExecutionLock) {
        // An observed Profile key is session-scoped. Never assign it the old shared storage
        // partition or make it persistent without a verified stable-profile resolver.
        //
        // The debug module lab sends the profile key as a canonical UUID minted per live Profile
        // object inside the Chrome process. That id is process-scoped, so storage partitions do
        // not survive a Chrome restart; production keeps refusing every unverified partition.
        runtimeExecutionBridge ?: RuntimeExecutionBridge(runtime) { profile ->
            val stable = profile.value.takeIf { BuildConfig.CHROME_EXEC_LAB }
                ?.let { value -> runCatching { UUID.fromString(value) }.getOrNull() }
            stable ?: throw RuntimeExecutionFailure("PROFILE_PARTITION_UNVERIFIED")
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

    private fun pageManager(): ExtensionPageManager =
        ExtensionPageHost.manager() ?: pages.also(ExtensionPageHost::install)

    private fun displayLocale(): Locale {
        val locales = app.resources.configuration.locales
        return if (locales.isEmpty) Locale.getDefault() else locales[0]
    }

    private fun InstalledExtension.summary(): ManagedExtension {
        val display = ExtensionDisplayMetadata.resolve(manifestJson, resources, displayLocale())
        val declarations = declaredPageKinds(manifestJson)
        val availablePages = if (enabled && pagePolicy.allows(id)) declarations else emptySet()
        return ManagedExtension(
            id, display.name, manifest.version.text, manifest.manifestVersion, enabled,
            compatibility?.permissions?.toSet() ?: manifest.permissions,
            grantedPermissions, manifest.patterns(), manifest.patterns(excluded = true), manifest.timings(), readIcon(manifest, resources),
            "${identity.installationId}:$generation", source,
            declaredHosts = compatibility?.declaredHostPatterns().orEmpty(),
            compatibilityGaps = compatibility?.compatibilityLabels().orEmpty(),
            executablePermissions = manifest.permissions.sorted(),
            optionalPermissions = compatibility?.optionalPermissions.orEmpty().distinct().sorted(),
            unavailablePermissions = (compatibility?.permissions.orEmpty().toSet() - manifest.permissions).sorted(),
            declaredPageKinds = declarations,
            pageKinds = availablePages,
        )
    }

    private fun declaredPageKinds(manifestJson: JsonObject): Set<ExtensionPageKind> =
        ExtensionPageKind.entries.filterTo(linkedSetOf()) { kind ->
            ExtensionPageManifest.declaration(manifestJson, kind) is ExtensionPageDeclarationResult.Declared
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
        private const val MAX_STORE_UPDATES_PER_RUN = 8
        private const val STORE_UPDATE_PACKAGE_TIMEOUT_MS = 120_000L
        private const val APP_PAGE_PROFILE = "cem-app"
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
