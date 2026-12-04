package dev.cem.runtime.worker.isolated

import android.Manifest
import android.app.Service
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SharedMemory
import android.util.Log
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.runtime.worker.NativeWorkerEngine
import dev.cem.runtime.worker.WorkerApiLimits
import dev.cem.runtime.worker.WorkerEvent
import dev.cem.runtime.worker.WorkerEventOutcome
import dev.cem.runtime.worker.WorkerLaunch
import dev.cem.runtime.worker.WorkerListener
import dev.cem.runtime.worker.WorkerSourceArchive
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** QuickJS host whose Linux UID is isolated from CEM storage, grants and network permissions. */
internal class IsolatedQuickJsWorkerService : Service() {
    private class PendingApiReply {
        private val completed = CountDownLatch(1)
        @Volatile private var value: String? = null

        fun complete(reply: String?) {
            value = reply
            completed.countDown()
        }

        fun await(): String? = if (
            completed.await(WorkerApiLimits.RESPONSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        ) value else null
    }

    private class ApiRequestSession(
        val id: String,
        val owner: Messenger,
        private val timingDiagnostics: Boolean,
    ) {
        private val nextRequestId = AtomicLong(1L)
        private val firstRpcTiming = AtomicBoolean(false)
        val pending = ConcurrentHashMap<Long, PendingApiReply>()

        fun dispatch(service: Messenger, request: String): ByteArray? {
            if (request.toByteArray(Charsets.UTF_8).size > WorkerApiLimits.MAX_REQUEST_BYTES) {
                return "{\"error\":\"LIMIT_EXCEEDED\"}".toByteArray(Charsets.UTF_8)
            }
            if (pending.size >= MAX_PENDING_API_REQUESTS) return null
            val requestId = nextRequestId.getAndIncrement()
            if (requestId <= 0L) return null
            val reply = PendingApiReply()
            if (pending.putIfAbsent(requestId, reply) != null) return null
            val message = Message.obtain(null, IsolatedWorkerProtocol.API_REQUEST).apply {
                data = Bundle().apply {
                    putString(IsolatedWorkerProtocol.KEY_SESSION, id)
                    putLong(IsolatedWorkerProtocol.KEY_API_REQUEST_ID, requestId)
                    putString(IsolatedWorkerProtocol.KEY_API_REQUEST, request)
                }
                replyTo = service
            }
            val measureFirstRpc = timingDiagnostics && firstRpcTiming.compareAndSet(false, true)
            val rpcStartedAt = if (measureFirstRpc) System.nanoTime() else 0L
            try {
                owner.send(message)
            } catch (_: Exception) {
                pending.remove(requestId, reply)
                if (measureFirstRpc) logFirstRpc(rpcStartedAt, replied = false)
                return null
            }
            val result = try {
                reply.await()?.toByteArray(Charsets.UTF_8)
                    ?.takeIf { it.size <= WorkerApiLimits.MAX_REPLY_BYTES }
            } finally {
                pending.remove(requestId, reply)
            }
            if (measureFirstRpc) logFirstRpc(rpcStartedAt, replied = result != null)
            return result
        }

        private fun logFirstRpc(startedAt: Long, replied: Boolean) {
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000.0
            Log.i(TIMING_TAG, "isolated_worker first_api_rpc_round_trip_ms=$elapsedMillis replied=$replied")
        }

        fun failPending() {
            pending.values.forEach { it.complete(null) }
            pending.clear()
        }

        private companion object {
            const val MAX_PENDING_API_REQUESTS = 8
        }
    }

    private data class Session(
        val engine: dev.cem.runtime.worker.WorkerEngineHandle,
        val api: ApiRequestSession,
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    private lateinit var handlerThread: HandlerThread
    private lateinit var endpoint: Messenger

    override fun onCreate() {
        super.onCreate()
        handlerThread = HandlerThread("cem-isolated-worker-ipc").apply { start() }
        endpoint = Messenger(Handler(handlerThread.looper, ::handleMessage))
    }

    override fun onBind(intent: android.content.Intent?): IBinder = endpoint.binder

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        sessions.values.forEach {
            it.api.failPending()
            runCatching { it.engine.terminate() }
        }
        sessions.clear()
        if (::handlerThread.isInitialized) handlerThread.quitSafely()
        super.onDestroy()
    }

    private fun handleMessage(message: Message): Boolean {
        if (!isOwnerProcess(message.sendingUid)) return true
        when (message.what) {
            IsolatedWorkerProtocol.START -> start(message)
            IsolatedWorkerProtocol.DELIVER -> deliver(message)
            IsolatedWorkerProtocol.TERMINATE -> terminate(message)
            IsolatedWorkerProtocol.API_RESULT -> resolveApiResult(message)
        }
        return true
    }

    private fun start(message: Message) {
        val callback = message.replyTo ?: return
        val data = message.data ?: Bundle.EMPTY
        val sessionId = data.getString(IsolatedWorkerProtocol.KEY_SESSION).orEmpty()
        if (!isSessionId(sessionId)) return startFailed(callback, sessionId, "worker session id is invalid")
        if (!isSandboxed()) return startFailed(callback, sessionId, "isolated worker process policy is unavailable")
        if (!NativeWorkerEngine.isAvailable) {
            return startFailed(callback, sessionId, NativeWorkerEngine.failureReason ?: "native worker is unavailable")
        }
        if (sessions.containsKey(sessionId)) return startFailed(callback, sessionId, "worker session already exists")

        val sourceMemory = getSourceMemory(data)
            ?: return startFailed(callback, sessionId, "worker source handoff is unavailable")
        val archive = try {
            readSource(sourceMemory)
        } catch (_: Exception) {
            return startFailed(callback, sessionId, "worker source handoff is invalid")
        } finally {
            runCatching { sourceMemory.close() }
        }
        val script = try {
            WorkerSourceArchive.decode(archive)
        } catch (_: Exception) {
            return startFailed(callback, sessionId, "worker source snapshot is invalid")
        }
        val request = try {
            val extensionId = data.boundedString(IsolatedWorkerProtocol.KEY_EXTENSION_ID, 128)
            val installationId = data.boundedString(IsolatedWorkerProtocol.KEY_INSTALLATION_ID, 256)
            val generation = data.getLong(IsolatedWorkerProtocol.KEY_GENERATION, -1L)
            val profile = data.boundedString(IsolatedWorkerProtocol.KEY_PROFILE, 512)
            val entryPoint = data.boundedString(IsolatedWorkerProtocol.KEY_ENTRY_POINT, 128)
            val incognito = data.getBoolean(IsolatedWorkerProtocol.KEY_INCOGNITO, true)
            require(generation >= 0L && !incognito && entryPoint == script.name)
            WorkerLaunch(
                InstallationRef(ExtensionInstallation(extensionId, installationId), generation),
                ProfileKey(profile),
                entryPoint,
            )
        } catch (_: Exception) {
            return startFailed(callback, sessionId, "worker launch identity is invalid")
        }
        val apiSurface = data.getString(IsolatedWorkerProtocol.KEY_API_SURFACE).orEmpty()
        if (apiSurface.length > WorkerApiLimits.MAX_SURFACE_CHARS || apiSurface.any(Char::isISOControl)) {
            return startFailed(callback, sessionId, "worker API surface is invalid")
        }
        val timingDiagnostics = data.getBoolean(IsolatedWorkerProtocol.KEY_TIMING_DIAGNOSTICS, false)
        val apiSession = ApiRequestSession(sessionId, callback, timingDiagnostics)

        val engineStartupStartedAt = if (timingDiagnostics) System.nanoTime() else 0L
        val listener = object : WorkerListener {
            override fun onStarted() {
                if (engineStartupStartedAt != 0L) {
                    val elapsedMillis = (System.nanoTime() - engineStartupStartedAt) / 1_000_000.0
                    Log.i(TIMING_TAG, "isolated_worker engine_ready_ms=$elapsedMillis")
                }
                send(callback, IsolatedWorkerProtocol.STARTED, sessionId)
            }

            override fun onStartFailed(reason: String) =
                startFailed(callback, sessionId, reason)

            override fun onEventSettled(eventId: Long, outcome: WorkerEventOutcome) {
                val code = when (outcome) {
                    WorkerEventOutcome.Completed -> 0
                    is WorkerEventOutcome.RetryableFailure -> 1
                    is WorkerEventOutcome.PermanentFailure -> 2
                }
                val reason = when (outcome) {
                    WorkerEventOutcome.Completed -> ""
                    is WorkerEventOutcome.RetryableFailure -> outcome.reason
                    is WorkerEventOutcome.PermanentFailure -> outcome.reason
                }
                send(callback, IsolatedWorkerProtocol.EVENT_SETTLED, sessionId) {
                    putLong(IsolatedWorkerProtocol.KEY_EVENT_ID, eventId)
                    putInt(IsolatedWorkerProtocol.KEY_OUTCOME, code)
                    putString(IsolatedWorkerProtocol.KEY_REASON, reason.take(IsolatedWorkerProtocol.MAX_REASON_CHARS))
                }
            }

            override fun onExited(reason: String) = send(callback, IsolatedWorkerProtocol.EXITED, sessionId) {
                putString(IsolatedWorkerProtocol.KEY_REASON, reason.take(IsolatedWorkerProtocol.MAX_REASON_CHARS))
            }
        }
        val engine = try {
            NativeWorkerEngine.open(
                request,
                script,
                listener,
                apiSurface,
            ) { rawRequest -> apiSession.dispatch(endpoint, rawRequest) }
        } catch (_: Exception) {
            apiSession.failPending()
            return startFailed(callback, sessionId, "native worker could not be opened")
        }
        if (sessions.putIfAbsent(sessionId, Session(engine, apiSession)) != null) {
            apiSession.failPending()
            runCatching { engine.terminate() }
            return startFailed(callback, sessionId, "worker session already exists")
        }
        try {
            engine.start()
        } catch (_: Exception) {
            sessions.remove(sessionId)?.api?.failPending()
            runCatching { engine.terminate() }
            startFailed(callback, sessionId, "native worker could not be started")
        }
    }

    private fun deliver(message: Message) {
        val data = message.data ?: return
        val sessionId = data.getString(IsolatedWorkerProtocol.KEY_SESSION).orEmpty()
        val session = sessions[sessionId] ?: return
        val eventId = data.getLong(IsolatedWorkerProtocol.KEY_EVENT_ID, -1L)
        val name = data.boundedStringOrNull(IsolatedWorkerProtocol.KEY_EVENT_NAME, 128)
        val payload = data.boundedStringOrNull(
            IsolatedWorkerProtocol.KEY_EVENT_PAYLOAD,
            WorkerApiLimits.MAX_EVENT_PAYLOAD_CHARS,
        )
        if (eventId < 0L || name.isNullOrEmpty() || name.any(Char::isISOControl) || payload == null) return
        runCatching { session.engine.deliver(eventId, WorkerEvent(name, payload)) }
    }

    private fun terminate(message: Message) {
        val sessionId = message.data?.getString(IsolatedWorkerProtocol.KEY_SESSION).orEmpty()
        sessions.remove(sessionId)?.let { session ->
            session.api.failPending()
            runCatching { session.engine.terminate() }
        }
    }

    private fun resolveApiResult(message: Message) {
        val data = message.data ?: return
        val sessionId = data.getString(IsolatedWorkerProtocol.KEY_SESSION).orEmpty()
        val session = sessions[sessionId] ?: return
        val requestId = data.getLong(IsolatedWorkerProtocol.KEY_API_REQUEST_ID, -1L)
        if (requestId <= 0L) return
        val reply = data.getString(IsolatedWorkerProtocol.KEY_API_REPLY)
            ?.takeIf { it.toByteArray(Charsets.UTF_8).size <= WorkerApiLimits.MAX_REPLY_BYTES }
        session.api.pending.remove(requestId)?.complete(reply)
    }

    private fun isOwnerProcess(sendingUid: Int): Boolean {
        val ownerUid = runCatching { packageManager.getApplicationInfo(packageName, 0).uid }.getOrNull()
        return ownerUid != null && sendingUid == ownerUid
    }

    private fun isSandboxed(): Boolean {
        val ownerUid = runCatching { packageManager.getApplicationInfo(packageName, 0).uid }.getOrNull()
            ?: return false
        return Process.myUid() != ownerUid && checkSelfPermission(Manifest.permission.INTERNET) != PackageManager.PERMISSION_GRANTED
    }

    private fun getSourceMemory(data: Bundle): SharedMemory? {
        @Suppress("DEPRECATION")
        return data.getParcelable(IsolatedWorkerProtocol.KEY_SOURCE) as? SharedMemory
    }

    private fun readSource(memory: SharedMemory): ByteArray {
        val size = memory.size
        require(size in 1..(2 * 1024 * 1024 + 32 * 1024))
        val mapped = memory.mapReadOnly()
        return try {
            require(mapped.remaining() == size)
            ByteArray(size).also(mapped::get)
        } finally {
            SharedMemory.unmap(mapped)
        }
    }

    private fun startFailed(callback: Messenger, sessionId: String, reason: String) =
        send(callback, IsolatedWorkerProtocol.START_FAILED, sessionId) {
            putString(IsolatedWorkerProtocol.KEY_REASON, reason.take(IsolatedWorkerProtocol.MAX_REASON_CHARS))
        }

    private fun send(callback: Messenger, code: Int, sessionId: String, data: Bundle.() -> Unit = {}) {
        val reply = Message.obtain(null, code).apply {
            this.data = Bundle().apply {
                putString(IsolatedWorkerProtocol.KEY_SESSION, sessionId)
                data()
            }
        }
        runCatching { callback.send(reply) }
    }

    private fun Bundle.boundedString(key: String, maxChars: Int): String =
        boundedStringOrNull(key, maxChars)?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("invalid worker field")

    private fun Bundle.boundedStringOrNull(key: String, maxChars: Int): String? =
        getString(key)?.takeIf { value ->
            value.length in 1..maxChars && value.none(Char::isISOControl)
        }

    private fun isSessionId(value: String): Boolean = try {
        value.length == 36 && UUID.fromString(value).toString() == value
    } catch (_: IllegalArgumentException) {
        false
    }

    private companion object {
        const val TIMING_TAG = "CemWorkerSmoke"
    }
}
