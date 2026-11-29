package dev.cem.manager

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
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
                HostRow(
                    row.getString("id")?.takeIf(InstallPaths::isExtensionId) ?: throw ManagerFailure("IPC_RESPONSE"),
                    row.getString("name")?.take(75) ?: throw ManagerFailure("IPC_RESPONSE"), row.getBoolean("enabled"),
                    row.getParcelable<Bitmap>("icon"), row.getString("revision") ?: throw ManagerFailure("IPC_RESPONSE"),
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
            )
        } ?: throw ManagerFailure("IMPORT_TIMEOUT")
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

    private companion object { val CODE = Regex("[A-Z0-9_:]+") }
}
