package dev.cem.manager

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import dev.cem.contract.CapabilityRequirement
import dev.cem.contract.HostCapability
import dev.cem.runtime.install.InstallPaths
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Main-process control plane. No provider URI is queryable, writable or openable. */
class HostProvider : ContentProvider() {
    private val repo by lazy { ManagerRepository.get(requireNotNull(context)) }
    private val sessions by lazy {
        HostSessions<IBinder>(
            report = repo::reportHost,
            onDeath = { scope.launch { runCatching { repo.closeRuntimeExecution() } } },
        )
    }
    private val calls = Semaphore(2)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val storeImports by lazy {
        HostStoreImports<IBinder>(scope, { it.isBinderAlive }, { id, token ->
            repo.prepareStore(id, token = token)
        }, repo::confirm, repo::cancel)
    }
    private val catalogLoading = AtomicBoolean()

    override fun onCreate(): Boolean {
        scope.launch { repo.extensions.collect { sessions.callback()?.notifyExtensionsChanged() } }
        return true
    }

    @Suppress("DEPRECATION") // API 28 minimum, plus raw Bundle type checks on this wire.
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        val pm = requireNotNull(context).packageManager
        if (!calls.tryAcquire()) return failure("IPC_BUSY")
        val identity = Binder.clearCallingIdentity()
        try {
            if (!authenticateChrome(pm, uid) || pid <= 0) throw SecurityException("CEM host caller denied")
            if (arg != null || extras == null || extras.getInt("schema", -1) != HostProtocol.SCHEMA) {
                return failure("IPC_SCHEMA")
            }
            val token = extras.getBinder("token") ?: return failure("IPC_SCHEMA")
            if (method == HostProtocol.REGISTER) {
                val info = pm.getPackageInfo(HostProtocol.CHROME, 0)
                val api = extras.getInt("api", -1)
                val split = extras.getString("split")
                val adapter = extras.getString("adapter")
                val menu = extras.getString("menu")
                val lastError = extras.getString("error")
                if (api !in 102..65_535 || split !in SPLIT_CODES || adapter !in ADAPTER_CODES ||
                    menu !in MENU_CODES || lastError != null && lastError !in ERROR_CODES
                ) return failure("IPC_STATUS")
                val status = HostStatus(
                    api, info.versionName.orEmpty().take(64), info.longVersionCode,
                    requireNotNull(split), requireNotNull(adapter), requireNotNull(menu), lastError,
                )
                if (!sessions.register(uid, pid, token, status, ::linkDeath)) return failure("IPC_SESSION")
                val enabled = repo.enabledCountIfLoaded()
                // Initialization is only triggered by the authenticated host or the local UI.
                if (enabled == null && catalogLoading.compareAndSet(false, true)) {
                    scope.launch {
                        try {
                            repo.refresh()
                            sessions.callback()?.notifyExtensionsChanged()
                        } catch (_: Exception) {
                            // The repository publishes a redacted error; the panel can retry by listing.
                        } finally {
                            catalogLoading.set(false)
                        }
                    }
                }
                return success().apply { putInt("enabled", enabled ?: -1) }
            }
            if (!sessions.owns(uid, pid, token)) return failure("IPC_SESSION")
            return when (method) {
                HostProtocol.LIST -> {
                    val offset = extras.getInt("offset", -1)
                    val expected = extras.getByteArray("catalog")
                    if (offset !in 0 until ManagerRepository.MAX_INSTALLS || offset % HostProtocol.PAGE_SIZE != 0 ||
                        (if (offset == 0) expected != null else expected?.size != 32)
                    ) {
                        failure("IPC_SCHEMA")
                    } else runBlocking {
                        withTimeoutOrNull(CALL_BUDGET_MS) {
                            repo.refresh()
                            val extensions = repo.extensions.value
                            val catalog = extensions.catalogDigest()
                            if (expected != null && !expected.contentEquals(catalog)) {
                                return@withTimeoutOrNull failure("IPC_CATALOG_CHANGED")
                            }
                            val rows = ArrayList(extensions.drop(offset).take(HostProtocol.PAGE_SIZE).map { row ->
                                Bundle().apply {
                                    putString("id", row.id)
                                    putString("name", row.name)
                                    putBoolean("enabled", row.enabled)
                                    putString("revision", row.revision)
                                    putParcelable("icon", row.icon)
                                }
                            })
                            success().apply {
                                putParcelableArrayList("rows", rows)
                                putByteArray("catalog", catalog)
                                putInt("total", extensions.size)
                                putInt("enabled", extensions.count { it.enabled })
                            }
                        } ?: failure("IPC_TIMEOUT")
                    }
                }
                HostProtocol.ENABLE -> {
                    val id = extras.getString("id")?.takeIf(InstallPaths::isExtensionId)
                    val revision = extras.getString("revision")?.takeIf { it.length in 34..52 && REVISION.matches(it) }
                    val enabled = extras.get("enabled") as? Boolean
                    if (id == null || revision == null || enabled == null) failure("IPC_SCHEMA")
                    else runBlocking {
                        withTimeoutOrNull(CALL_BUDGET_MS) {
                            repo.setEnabled(id, enabled, revision)
                            success()
                        } ?: failure("IPC_TIMEOUT")
                    }
                }
                HostProtocol.STORE_START, HostProtocol.STORE_PREVIEW,
                HostProtocol.STORE_CONFIRM, HostProtocol.STORE_DISCARD -> storeCall(method, token, extras)
                HostProtocol.RUNTIME_OPEN_DOCUMENT, HostProtocol.RUNTIME_PHASE, HostProtocol.RUNTIME_BIND,
                HostProtocol.RUNTIME_DISPATCH, HostProtocol.RUNTIME_CLOSE_DOCUMENT,
                HostProtocol.RUNTIME_CLOSE_SESSION -> runtimeCall(method, extras)
                else -> failure("IPC_METHOD")
            }
        } catch (exception: SecurityException) {
            throw exception
        } catch (exception: Exception) {
            return failure(managerErrorCode(exception))
        } finally {
            Binder.restoreCallingIdentity(identity)
            calls.release()
        }
    }

    @Suppress("DEPRECATION")
    private fun runtimeCall(method: String, extras: Bundle): Bundle {
        if (extras.getInt("runtimeSchema", -1) != HostProtocol.RUNTIME_SCHEMA) return failure("IPC_SCHEMA")
        return try {
            runBlocking {
                withTimeoutOrNull(CALL_BUDGET_MS) {
                    when (method) {
                        HostProtocol.RUNTIME_OPEN_DOCUMENT -> {
                            val session = uuidField(extras, "session") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val profile = uuidField(extras, "profile") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val frame = uuidField(extras, "frame") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val document = uuidField(extras, "document") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val url = extras.getString("url")?.takeIf { it.length in 1..8_192 }
                                ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val mainFrame = extras.get("mainFrame") as? Boolean
                                ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val offTheRecord = extras.get("offTheRecord") as? Boolean
                                ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            capabilityFailure(
                                if (mainFrame) "document.open.main_frame" else "document.open.subframe",
                                HostCapability.TAB_LIFECYCLE,
                                HostCapability.TARGET_IDENTITY,
                                HostCapability.PROFILE_IDENTITY,
                                HostCapability.DOCUMENT_IDENTITY,
                                HostCapability.FRAME_LIFECYCLE,
                                HostCapability.CONTENT_SCRIPT,
                            )?.let { return@withTimeoutOrNull it }
                            repo.openRuntimeDocument(session, profile, frame, document, url, mainFrame, offTheRecord)
                            success()
                        }
                        HostProtocol.RUNTIME_PHASE -> {
                            val session = uuidField(extras, "session") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val profile = uuidField(extras, "profile") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val frame = uuidField(extras, "frame") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val document = uuidField(extras, "document") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val timing = extras.getString("timing")?.takeIf { it.length <= 32 }
                                ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val timingCapability = when (timing) {
                                "document_start" -> HostCapability.DOCUMENT_START
                                "document_end" -> HostCapability.DOCUMENT_END
                                "document_idle" -> HostCapability.DOCUMENT_IDLE
                                else -> return@withTimeoutOrNull failure("IPC_SCHEMA")
                            }
                            capabilityFailure(
                                "content_script.$timing",
                                HostCapability.CONTENT_SCRIPT,
                                HostCapability.EXTENSION_RESOURCE,
                                HostCapability.ISOLATED_WORLD,
                                HostCapability.MULTIPLE_WORLDS,
                                timingCapability,
                            )?.let { return@withTimeoutOrNull it }
                            val phase = repo.runtimePhase(session, profile, frame, document, timing)
                            success().apply {
                                putParcelableArrayList("batches", ArrayList(phase.batches.map { batch ->
                                    Bundle().apply {
                                        putString("endpoint", batch.endpoint)
                                        putString("id", batch.extensionId)
                                        putString("installation", batch.installationId)
                                        putLong("generation", batch.generation)
                                        putString("version", batch.version)
                                        putString("manifest", batch.manifestText)
                                        putBoolean("storageAllowed", batch.storageAllowed)
                                        putStringArrayList("paths", ArrayList(batch.scripts.map { it.path }))
                                        putStringArrayList("scripts", ArrayList(batch.scripts.map { it.text }))
                                    }
                                }))
                                putParcelableArrayList("unavailable", ArrayList(phase.unavailable.map { gap ->
                                    Bundle().apply {
                                        putString("id", gap.extensionId)
                                        putInt("index", gap.scriptIndex)
                                        putString("timing", gap.timing)
                                    }
                                }))
                            }
                        }
                        HostProtocol.RUNTIME_BIND -> {
                            val endpoint = uuidField(extras, "endpoint") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val contextId = uuidField(extras, "context") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            capabilityFailure(
                                "execution_context.bind",
                                HostCapability.TARGET_IDENTITY,
                                HostCapability.PROFILE_IDENTITY,
                                HostCapability.DOCUMENT_IDENTITY,
                                HostCapability.FRAME_LIFECYCLE,
                                HostCapability.ISOLATED_WORLD,
                                HostCapability.MULTIPLE_WORLDS,
                                HostCapability.RUNTIME_MESSAGING,
                            )?.let { return@withTimeoutOrNull it }
                            if (repo.bindRuntimeEndpoint(endpoint, contextId)) success() else failure("INVALID_CONTEXT")
                        }
                        HostProtocol.RUNTIME_DISPATCH -> {
                            val endpoint = uuidField(extras, "endpoint") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val contextId = uuidField(extras, "context") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val request = extras.getString("request")?.takeIf { it.length <= 65_536 }
                                ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            capabilityFailure(
                                "api.storage.local",
                                HostCapability.RUNTIME_MESSAGING,
                                HostCapability.API_DISPATCH,
                                HostCapability.STORAGE_API,
                            )?.let { return@withTimeoutOrNull it }
                            val reply = repo.dispatchRuntimeRequest(endpoint, contextId, request)
                            success().apply {
                                putString("reply", reply.wire)
                                putParcelableArrayList("events", ArrayList(reply.events.map { event ->
                                    Bundle().apply {
                                        putString("endpoint", event.endpoint)
                                        putString("name", event.name)
                                        putString("arguments", event.arguments)
                                    }
                                }))
                            }
                        }
                        HostProtocol.RUNTIME_CLOSE_DOCUMENT -> {
                            val session = uuidField(extras, "session") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val profile = uuidField(extras, "profile") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val frame = uuidField(extras, "frame") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            val document = uuidField(extras, "document") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            repo.closeRuntimeDocument(session, profile, frame, document)
                            success()
                        }
                        HostProtocol.RUNTIME_CLOSE_SESSION -> {
                            val session = uuidField(extras, "session") ?: return@withTimeoutOrNull failure("IPC_SCHEMA")
                            repo.closeRuntimeSession(session)
                            success()
                        }
                        else -> failure("IPC_METHOD")
                    }
                } ?: failure("IPC_TIMEOUT")
            }
        } catch (exception: Exception) {
            failure(managerErrorCode(exception))
        }
    }

    private fun capabilityFailure(scenario: String, vararg capabilities: HostCapability): Bundle? {
        val decision = repo.capabilityDecision(capabilities.map { CapabilityRequirement(it, scenario) })
        if (decision.allowed) return null
        val first = decision.failures.first()
        return failure("CAPABILITY_UNAVAILABLE").apply {
            putString("capability", first.capability.name)
            putString("status", first.status.name)
            putString("reason", first.reason.take(256))
            putStringArrayList("missingCapabilities", ArrayList(decision.failures.map { it.capability.name }.distinct()))
        }
    }

    private fun uuidField(extras: Bundle, key: String): String? =
        extras.getString(key)?.takeIf { it.length == 36 && UUID_VALUE.matches(it) }

    private fun storeCall(method: String, owner: IBinder, extras: Bundle): Bundle {
        val request = extras.getString("request")?.takeIf { it.length == 36 && REQUEST_ID.matches(it) }
            ?: return failure("IPC_SCHEMA")
        return when (method) {
            HostProtocol.STORE_START -> {
                val id = extras.getString("id")?.takeIf(InstallPaths::isExtensionId) ?: return failure("IPC_SCHEMA")
                storeImports.start(owner, request, id)
                success()
            }
            HostProtocol.STORE_PREVIEW -> success().apply {
                storeImports.preview(owner, request)?.let { preview ->
                    putBoolean("ready", true)
                    putString("id", checkNotNull(preview.extensionId))
                    putString("name", preview.name)
                    preview.description?.let { putString("description", it) }
                    putString("version", preview.version)
                    putInt("manifestVersion", preview.manifestVersion)
                    putStringArrayList("permissions", ArrayList(preview.requestedPermissions.sorted()))
                    putStringArrayList("matches", ArrayList(preview.matches))
                    putStringArrayList("excludes", ArrayList(preview.excludeMatches))
                    putStringArrayList("timings", ArrayList(preview.timings))
                    putStringArrayList("unavailablePermissions", preview.unavailablePermissions.wirePreviewList())
                    putStringArrayList("optionalPermissions", preview.optionalPermissions.wirePreviewList())
                    putStringArrayList("declaredHosts", preview.declaredHosts.wirePreviewList())
                    putStringArrayList("compatibilityGaps", preview.compatibilityGaps.wirePreviewList())
                }
            }
            HostProtocol.STORE_CONFIRM -> {
                val grants = extras.getStringArrayList("grants")
                    ?.takeIf { values -> values.size <= 64 && values.all { it.length in 1..64 } }
                    ?: return failure("IPC_SCHEMA")
                runBlocking {
                    withTimeoutOrNull(CALL_BUDGET_MS) {
                        storeImports.confirm(owner, request, grants.toSet())
                        success()
                    } ?: failure("IPC_TIMEOUT")
                }
            }
            HostProtocol.STORE_DISCARD -> {
                storeImports.discard(owner, request)
                success()
            }
            else -> failure("IPC_METHOD")
        }
    }

    private fun List<String>.wirePreviewList(): ArrayList<String> = ArrayList(take(64).map { it.take(512) })

    private fun linkDeath(token: IBinder, onDeath: () -> Unit): Boolean = try {
        if (token is Binder || !token.isBinderAlive) false else {
            token.linkToDeath({
                onDeath()
                storeImports.discard(token)
            }, 0)
            token.isBinderAlive
        }
    } catch (_: RemoteException) {
        false
    }

    private fun IBinder.notifyExtensionsChanged() {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(HostProtocol.CALLBACK_DESCRIPTOR)
            transact(HostProtocol.CHANGE, data, null, IBinder.FLAG_ONEWAY)
        } catch (_: RemoteException) {
            // The Binder death recipient owns state transitions.
        } catch (_: RuntimeException) {
            // A stale/failing callback does not block installation or affect owner state.
        } finally {
            data.recycle()
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = unavailable()
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = unavailable()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = unavailable()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = unavailable()

    private fun unavailable(): Nothing = throw UnsupportedOperationException("CEM host provider is call-only")
    private fun success() = Bundle().apply { putBoolean("ok", true) }
    private fun failure(code: String) = Bundle().apply { putString("error", code) }

    private companion object {
        const val CALL_BUDGET_MS = 4_000L
        val REVISION = Regex("[0-9a-f]{32}:[1-9][0-9]{0,18}")
        val REQUEST_ID = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val UUID_VALUE = REQUEST_ID
        val SPLIT_CODES = setOf("AVAILABLE", "MISSING", "FAILED")
        val ADAPTER_CODES = setOf("CHROME_158", "UNSUPPORTED", "UNAVAILABLE")
        val MENU_CODES = setOf("NOT_INSTALLED", "ARMED", "INSERTED", "CLICKED", "UNSUPPORTED", "FAILED", "ID_CONFLICT")
        val ERROR_CODES = setOf("SPLIT_MISSING", "SPLIT_FAILED", "UNKNOWN_CHROME_BUILD", "MENU_BINDINGS", "MENU_HOOK", "MENU_ID_CONFLICT")
    }
}
