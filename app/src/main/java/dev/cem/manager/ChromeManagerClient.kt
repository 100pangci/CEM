package dev.cem.manager

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import dev.cem.runtime.install.ExtensionDisplayMetadata
import dev.cem.runtime.install.InstallPaths
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Injected Chrome-side control client; does not receive an executable extension payload. */
internal class ChromeManagerClient(
    private val app: Application,
    private val module: ApplicationInfo,
    initialStatus: HostStatus,
) : Application.ActivityLifecycleCallbacks {
    private val status = AtomicReference(initialStatus)
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val io = Mutex()
    private val mutableChanges = MutableStateFlow(0L)
    val changes = mutableChanges.asStateFlow()
    @Volatile var enabledCount: Int? = null
        private set

    private val token = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != HostProtocol.CHANGE || Binder.getCallingUid() != module.uid ||
                flags and IBinder.FLAG_ONEWAY == 0
            ) return false
            data.enforceInterface(HostProtocol.CALLBACK_DESCRIPTOR)
            if (data.dataAvail() != 0) return false
            mutableChanges.update { it + 1 }
            refreshRequests.trySend(Unit)
            return true
        }
    }

    fun start() {
        app.registerActivityLifecycleCallbacks(this)
        scope.launch {
            for (request in refreshRequests) {
                try {
                    transact { register(it); Unit }
                } catch (_: Exception) {
                    enabledCount = null
                }
            }
        }
        refreshRequests.trySend(Unit)
    }

    fun report(transform: (HostStatus) -> HostStatus) {
        status.updateAndGet(transform)
        refreshRequests.trySend(Unit)
    }

    fun openManager(activity: Activity): Boolean = try {
        activity.startActivity(Intent(HostProtocol.MANAGE_ACTION)
            .setClassName(module.packageName, HostProtocol.ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        true
    } catch (_: RuntimeException) {
        false
    }

    suspend fun list(): List<HostRow> = transact { call ->
        register(call)
        try {
            listCatalog(call)
        } catch (error: ManagerFailure) {
            if (error.code != "IPC_CATALOG_CHANGED") throw error
            listCatalog(call) // Retry one read, never retry a write automatically.
        }
    }

    @Suppress("DEPRECATION")
    private fun listCatalog(call: (String, Bundle) -> Bundle): List<HostRow> {
        var catalog: ByteArray? = null
        val result = mutableListOf<HostRow>()
        for (offset in 0 until ManagerRepository.MAX_INSTALLS step HostProtocol.PAGE_SIZE) {
            val payload = call(HostProtocol.LIST, Bundle().apply {
                putInt("offset", offset)
                catalog?.let { putByteArray("catalog", it) }
            })
            catalog = payload.getByteArray("catalog")?.takeIf { it.size == 32 } ?: throw ManagerFailure("IPC_RESPONSE")
            val rows = payload.getParcelableArrayList<Bundle>("rows") ?: throw ManagerFailure("IPC_RESPONSE")
            val total = payload.getInt("total", -1)
            val enabled = payload.getInt("enabled", -1)
            if (total !in offset..ManagerRepository.MAX_INSTALLS || enabled !in 0..total ||
                rows.size != minOf(HostProtocol.PAGE_SIZE, total - offset)
            ) throw ManagerFailure("IPC_RESPONSE")
            result += rows.map { row ->
                val declaredPageKinds = row.boundedStrings("declaredPageKinds", PAGE_KINDS)
                val pageKinds = row.boundedStrings("pageKinds", PAGE_KINDS)
                if (!declaredPageKinds.containsAll(pageKinds)) throw ManagerFailure("IPC_RESPONSE")
                HostRow(
                    row.getString("id")?.takeIf(InstallPaths::isExtensionId) ?: throw ManagerFailure("IPC_RESPONSE"),
                    row.getString("name")?.take(75) ?: throw ManagerFailure("IPC_RESPONSE"), row.getBoolean("enabled"),
                    row.getParcelable<Bitmap>("icon"), row.getString("revision") ?: throw ManagerFailure("IPC_RESPONSE"),
                    pageKinds = pageKinds.toSet(),
                    declaredPageKinds = declaredPageKinds.toSet(),
                    executablePermissions = row.boundedStrings("executablePermissions"),
                    optionalPermissions = row.boundedStrings("optionalPermissions"),
                    unavailablePermissions = row.boundedStrings("unavailablePermissions"),
                    grantedPermissions = row.boundedStrings("grantedPermissions").toSet(),
                )
            }
            if (result.size == total) {
                enabledCount = enabled
                return result
            }
        }
        throw ManagerFailure("IPC_RESPONSE")
    }

    suspend fun setEnabled(row: HostRow, enabled: Boolean) = transact { call ->
        register(call)
        call(HostProtocol.ENABLE, Bundle().apply {
            putString("id", row.id)
            putString("revision", row.revision)
            putBoolean("enabled", enabled)
        })
        Unit
    }

    /**
     * Replaces the owner-granted executable permissions for one row.
     *
     * The caller must pass a subset of [HostRow.executablePermissions]; the provider re-checks the
     * installation revision and the store re-validates the subset. A change revokes old runtime
     * leases, so the panel must re-list afterwards.
     */
    suspend fun setGrantedPermissions(row: HostRow, grants: Set<String>) {
        if (grants.size > PERMISSION_LIST_LIMIT ||
            grants.any { it.length !in 1..PERMISSION_CHARS } ||
            !row.executablePermissions.containsAll(grants)
        ) throw ManagerFailure("INVALID_ARGUMENTS")
        transact { call ->
            register(call)
            call(HostProtocol.SET_GRANTS, Bundle().apply {
                putString("id", row.id)
                putString("revision", row.revision)
                putStringArrayList("grants", ArrayList(grants.sorted()))
            })
            Unit
        }
    }

    /**
     * Requests one typed extension page launch for [row].
     *
     * The manager validates the row revision and manifest declaration, allocates a one-time page
     * token and returns an immutable one-shot [PendingIntent] targeting CEM's non-exported
     * [dev.cem.runtime.pages.android.ExtensionPageActivity]. The caller must only `send()` it once;
     * a second send fails with [PendingIntent.CanceledException]. Opening a page never grants an API
     * permission or an execution lease.
     */
    suspend fun openExtensionPage(row: HostRow, kind: String): PendingIntent {
        if (kind !in PAGE_KINDS) throw ManagerFailure("PAGE_NOT_DECLARED")
        if (kind !in row.pageKinds) {
            throw ManagerFailure(if (kind in row.declaredPageKinds) "PAGE_HOST_DISABLED" else "PAGE_NOT_DECLARED")
        }
        val payload = transact { call ->
            register(call)
            call(HostProtocol.OPEN_PAGE, Bundle().apply {
                putString("id", row.id)
                putString("revision", row.revision)
                putString("kind", kind)
            })
        }
        return payload.getParcelable<PendingIntent>("launch") ?: throw ManagerFailure("IPC_RESPONSE")
    }

    suspend fun openRuntimeDocument(
        session: String,
        profile: String,
        frame: String,
        document: String,
        url: String,
        mainFrame: Boolean,
        offTheRecord: Boolean,
    ) {
        executionCall(HostProtocol.RUNTIME_OPEN_DOCUMENT, Bundle().apply {
            putString("session", session)
            putString("profile", profile)
            putString("frame", frame)
            putString("document", document)
            putString("url", url)
            putBoolean("mainFrame", mainFrame)
            putBoolean("offTheRecord", offTheRecord)
        })
    }

    @Suppress("DEPRECATION")
    suspend fun runtimePhase(session: String, profile: String, frame: String, document: String, timing: String): ExecutionPhase {
        val payload = executionCall(HostProtocol.RUNTIME_PHASE, Bundle().apply {
            putString("session", session)
            putString("profile", profile)
            putString("frame", frame)
            putString("document", document)
            putString("timing", timing)
        })
        val batches = payload.getParcelableArrayList<Bundle>("batches") ?: throw ManagerFailure("IPC_RESPONSE")
        val unavailable = payload.getParcelableArrayList<Bundle>("unavailable") ?: throw ManagerFailure("IPC_RESPONSE")
        if (batches.size > ManagerRepository.MAX_INSTALLS || unavailable.size > 256) throw ManagerFailure("IPC_RESPONSE")
        val scriptsBytes = longArrayOf(0L)
        val decodedBatches = batches.map { row ->
            val endpoint = row.getString("endpoint")?.takeIf(::isRuntimeToken) ?: throw ManagerFailure("IPC_RESPONSE")
            val id = row.getString("id")?.takeIf(InstallPaths::isExtensionId) ?: throw ManagerFailure("IPC_RESPONSE")
            // Installation ids are opaque bounded strings (the store mints 32 hex chars), not
            // runtime tokens; the bridge only echoes them back to the same installation.
            val installation = row.getString("installation")?.takeIf {
                it.length in 1..256 && it.none(Char::isISOControl)
            } ?: throw ManagerFailure("IPC_RESPONSE")
            val generation = row.getLong("generation", -1L).takeIf { it > 0L } ?: throw ManagerFailure("IPC_RESPONSE")
            val version = row.getString("version")?.takeIf { it.length in 1..64 } ?: throw ManagerFailure("IPC_RESPONSE")
            val manifest = row.getString("manifest")?.takeIf { it.length <= 256 * 1024 } ?: throw ManagerFailure("IPC_RESPONSE")
            if (!row.containsKey("storageAllowed")) throw ManagerFailure("IPC_RESPONSE")
            val paths = row.getStringArrayList("paths") ?: throw ManagerFailure("IPC_RESPONSE")
            val texts = row.getStringArrayList("scripts") ?: throw ManagerFailure("IPC_RESPONSE")
            if (paths.isEmpty() || paths.size != texts.size || paths.size > 64) throw ManagerFailure("IPC_RESPONSE")
            val methods = row.getStringArrayList("methods")?.takeIf { values ->
                values.size <= MAX_METHODS &&
                    values.all { name -> name != null && name.length in 1..MAX_WIRE_NAME && name.none(Char::isISOControl) }
            }.orEmpty()
            val apiSurface = row.getString("apiSurface")?.takeIf { it.length <= MAX_METADATA_CHARS }
                ?: throw ManagerFailure("IPC_RESPONSE")
            val i18nSnapshot = row.getString("i18n")?.takeIf { it.length <= MAX_METADATA_CHARS }
            val events = row.getStringArrayList("events")?.takeIf { values ->
                values.size <= MAX_EVENTS &&
                    values.all { name -> name != null && name.length in 1..MAX_WIRE_NAME && name.none(Char::isISOControl) }
            }.orEmpty()
            val files = paths.indices.map { index ->
                val path = paths[index].takeIf { it.length in 1..4096 } ?: throw ManagerFailure("IPC_RESPONSE")
                val text = texts[index].takeIf { it.length <= 256 * 1024 } ?: throw ManagerFailure("IPC_RESPONSE")
                scriptsBytes[0] += path.toByteArray(Charsets.UTF_8).size + text.toByteArray(Charsets.UTF_8).size
                if (scriptsBytes[0] > 256 * 1024) throw ManagerFailure("IPC_RESPONSE")
                ExecutionScript(path, text)
            }
            ExecutionBatch(
                endpoint, id, installation, generation, version, manifest, row.getBoolean("storageAllowed"), files,
                registeredMethods = methods.distinct(),
                apiSurfaceJson = apiSurface,
                i18nSnapshotJson = i18nSnapshot,
                deliveredEvents = events.distinct(),
            )
        }
        val decodedUnavailable = unavailable.map { row ->
            val id = row.getString("id")?.takeIf(InstallPaths::isExtensionId) ?: throw ManagerFailure("IPC_RESPONSE")
            val index = row.getInt("index", -1).takeIf { it in 0..4096 } ?: throw ManagerFailure("IPC_RESPONSE")
            val phase = row.getString("timing")?.takeIf { it.length <= 32 } ?: throw ManagerFailure("IPC_RESPONSE")
            ExecutionTimingGap(id, index, phase)
        }
        return ExecutionPhase(decodedBatches, decodedUnavailable)
    }

    suspend fun bindRuntimeEndpoint(endpoint: String, context: String) {
        executionCall(HostProtocol.RUNTIME_BIND, Bundle().apply {
            putString("endpoint", endpoint)
            putString("context", context)
        })
    }

    @Suppress("DEPRECATION")
    suspend fun dispatchRuntimeRequest(endpoint: String, context: String, request: String): ExecutionReply {
        val payload = executionCall(HostProtocol.RUNTIME_DISPATCH, Bundle().apply {
            putString("endpoint", endpoint)
            putString("context", context)
            putString("request", request)
        })
        val wire = payload.getString("reply")?.takeIf { it.length <= 65_536 } ?: throw ManagerFailure("IPC_RESPONSE")
        val rows = payload.getParcelableArrayList<Bundle>("events") ?: throw ManagerFailure("IPC_RESPONSE")
        if (rows.size > 4_096) throw ManagerFailure("IPC_RESPONSE")
        val events = rows.map { row ->
            val target = row.getString("endpoint")?.takeIf(::isRuntimeToken) ?: throw ManagerFailure("IPC_RESPONSE")
            val name = row.getString("name")?.takeIf { it == "storage.onChanged" } ?: throw ManagerFailure("IPC_RESPONSE")
            val arguments = row.getString("arguments")?.takeIf { it.length <= 65_536 } ?: throw ManagerFailure("IPC_RESPONSE")
            ExecutionEvent(target, name, arguments)
        }
        return ExecutionReply(wire, events)
    }

    suspend fun closeRuntimeDocument(session: String, profile: String, frame: String, document: String) {
        executionCall(HostProtocol.RUNTIME_CLOSE_DOCUMENT, Bundle().apply {
            putString("session", session); putString("profile", profile); putString("frame", frame); putString("document", document)
        })
    }

    suspend fun closeRuntimeSession(session: String) {
        executionCall(HostProtocol.RUNTIME_CLOSE_SESSION, Bundle().apply { putString("session", session) })
    }

    /** Pulls queued runtime deliveries (message responses, incoming messages, storage changes). */
    @Suppress("DEPRECATION")
    suspend fun drainRuntimeEvents(endpoint: String, context: String): List<ExecutionEvent> {
        val payload = executionCall(HostProtocol.RUNTIME_DRAIN, Bundle().apply {
            putString("endpoint", endpoint)
            putString("context", context)
        })
        val rows = payload.getParcelableArrayList<Bundle>("events") ?: throw ManagerFailure("IPC_RESPONSE")
        if (rows.size > MAX_DRAIN_EVENTS) throw ManagerFailure("IPC_RESPONSE")
        return rows.map { row ->
            val target = row.getString("endpoint")?.takeIf(::isRuntimeToken) ?: throw ManagerFailure("IPC_RESPONSE")
            val name = row.getString("name")?.takeIf { it.length in 1..MAX_WIRE_NAME && it.none(Char::isISOControl) }
                ?: throw ManagerFailure("IPC_RESPONSE")
            val arguments = row.getString("arguments")?.takeIf { it.length <= 65_536 } ?: throw ManagerFailure("IPC_RESPONSE")
            ExecutionEvent(target, name, arguments)
        }
    }

    suspend fun listenRuntimeMessages(endpoint: String, context: String, enabled: Boolean) {
        executionCall(HostProtocol.RUNTIME_LISTEN_MESSAGES, Bundle().apply {
            putString("endpoint", endpoint)
            putString("context", context)
            putBoolean("enabled", enabled)
        })
    }

    private suspend fun executionCall(method: String, fields: Bundle): Bundle = transact { call ->
        register(call)
        fields.putInt("runtimeSchema", HostProtocol.RUNTIME_SCHEMA)
        call(method, fields)
    }

    private fun isRuntimeToken(value: String): Boolean = value.length == 36 && RUNTIME_TOKEN.matches(value)

    suspend fun fetchStorePreview(request: String, extensionId: String): HostStorePreview {
        transact { call ->
            register(call)
            call(HostProtocol.STORE_START, storeRequest(request).apply { putString("id", extensionId) })
        }
        return withTimeoutOrNull(95_000L) {
            var fields = readStorePreview(request)
            while (!fields.getBoolean("ready")) {
                delay(650L)
                fields = readStorePreview(request)
            }
            if (fields.getString("id") != extensionId) throw ManagerFailure("IPC_RESPONSE")
            HostStorePreview(
                extensionId,
                fields.getString("name") ?: throw ManagerFailure("IPC_RESPONSE"),
                fields.getString("version") ?: throw ManagerFailure("IPC_RESPONSE"),
                fields.getInt("manifestVersion", -1).takeIf { it == 3 } ?: throw ManagerFailure("IPC_RESPONSE"),
                fields.getStringArrayList("permissions") ?: throw ManagerFailure("IPC_RESPONSE"),
                fields.getStringArrayList("matches") ?: throw ManagerFailure("IPC_RESPONSE"),
                fields.getStringArrayList("excludes") ?: throw ManagerFailure("IPC_RESPONSE"),
                fields.getStringArrayList("timings") ?: throw ManagerFailure("IPC_RESPONSE"),
                fields.optionalPreviewList("unavailablePermissions"),
                fields.optionalPreviewList("optionalPermissions"),
                fields.optionalPreviewList("declaredHosts"),
                fields.optionalPreviewList("compatibilityGaps"),
                fields.getString("description")?.takeIf { it.length <= ExtensionDisplayMetadata.MAX_DESCRIPTION_CHARS },
            )
        } ?: throw ManagerFailure("IMPORT_TIMEOUT")
    }

    private fun Bundle.optionalPreviewList(key: String): List<String> {
        if (!containsKey(key)) return emptyList()
        return getStringArrayList(key)?.takeIf { items -> items.size <= 64 && items.all { it.length <= 512 } }
            ?: throw ManagerFailure("IPC_RESPONSE")
    }

    /** Optional bounded string list; unknown page-kind wire names fail the whole catalog read. */
    private fun Bundle.boundedStrings(
        key: String,
        allowed: Set<String>? = null,
        limit: Int = PERMISSION_LIST_LIMIT,
        maxChars: Int = MAX_PERMISSION_CHARS,
    ): List<String> {
        if (!containsKey(key)) return emptyList()
        val values = getStringArrayList(key) ?: throw ManagerFailure("IPC_RESPONSE")
        if (values.size > limit || values.any { it.length !in 1..maxChars } ||
            (allowed != null && values.any { it !in allowed })
        ) throw ManagerFailure("IPC_RESPONSE")
        return values
    }

    private suspend fun readStorePreview(request: String): Bundle = transact { call ->
        call(HostProtocol.STORE_PREVIEW, storeRequest(request))
    }

    suspend fun confirmStore(request: String, grants: Set<String>) {
        transact { call ->
            call(HostProtocol.STORE_CONFIRM, storeRequest(request).apply {
                putStringArrayList("grants", ArrayList(grants))
            })
        }
    }

    fun discardStore(request: String) {
        scope.launch {
            runCatching { transact { call -> call(HostProtocol.STORE_DISCARD, storeRequest(request)) } }
        }
    }

    private fun storeRequest(request: String) = Bundle().apply { putString("request", request) }

    private fun register(call: (String, Bundle) -> Bundle) {
        val report = status.get()
        val response = call(HostProtocol.REGISTER, Bundle().apply {
            putInt("api", report.apiVersion)
            putString("split", report.split)
            putString("adapter", report.adapter)
            putString("menu", report.menu)
            putString("error", report.lastError)
            putString("adapterEvidence", report.adapterEvidence)
            putString("cacheState", report.cacheState)
            if (report.anchorDiagnostics.isNotEmpty()) {
                putString("anchorDiagnostics", report.anchorDiagnostics)
            }
            if (report.adapterStates.keys == ADAPTER_STATE_KEYS) {
                putBundle("adapterStates", Bundle().apply {
                    ADAPTER_STATE_KEYS.forEach { key -> putString(key, report.adapterStates.getValue(key)) }
                })
            }
        })
        enabledCount = response.getInt("enabled", -1).takeIf { it in 0..ManagerRepository.MAX_INSTALLS }
    }

    @Suppress("DEPRECATION")
    private suspend fun <T : Any> transact(block: ((String, Bundle) -> Bundle) -> T): T =
        withTimeoutOrNull(8_000) {
            withContext(Dispatchers.IO) {
                io.withLock {
                    val provider = app.packageManager.resolveContentProvider(HostProtocol.AUTHORITY, 0)
                    if (provider?.packageName != module.packageName || provider.applicationInfo.uid != module.uid ||
                        provider.applicationInfo.sourceDir != module.sourceDir || provider.name != HostProvider::class.java.name
                    ) throw ManagerFailure("IPC_OWNER_UNVERIFIED")
                    app.contentResolver.acquireUnstableContentProviderClient(HostProtocol.uri)?.use { client ->
                        block { method, fields ->
                            fields.putInt("schema", HostProtocol.SCHEMA)
                            fields.putBinder("token", token)
                            val result = client.call(method, null, fields) ?: throw ManagerFailure("IPC_RESPONSE")
                            if (!result.getBoolean("ok")) {
                                val code = result.getString("error")?.takeIf { it.length <= 64 && CODE.matches(it) }
                                throw ManagerFailure(code ?: "IPC_RESPONSE")
                            }
                            result
                        }
                    } ?: throw ManagerFailure("IPC_UNAVAILABLE")
                }
            }
        } ?: throw ManagerFailure("IPC_TIMEOUT")

    override fun onActivityResumed(activity: Activity) { refreshRequests.trySend(Unit) }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private companion object {
        const val MAX_METHODS = 128
        const val MAX_EVENTS = 64
        const val MAX_DRAIN_EVENTS = 128
        const val MAX_WIRE_NAME = 128
        const val MAX_METADATA_CHARS = 65_536
        const val PERMISSION_LIST_LIMIT = 64
        const val PERMISSION_CHARS = 64
        const val MAX_PERMISSION_CHARS = 1_024
        val PAGE_KINDS = setOf("popup", "options")
        val ADAPTER_STATE_KEYS = setOf("host", "menu", "execution")
        val CODE = Regex("[A-Z0-9_:]+")
        val RUNTIME_TOKEN = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
