package dev.cem.runtime.worker.isolated

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SharedMemory
import android.system.OsConstants
import dev.cem.runtime.worker.WorkerApiBackend
import dev.cem.runtime.worker.WorkerApiBridge
import dev.cem.runtime.worker.WorkerApiLimits
import dev.cem.runtime.worker.WorkerBackend
import dev.cem.runtime.worker.WorkerEvent
import dev.cem.runtime.worker.WorkerEventOutcome
import dev.cem.runtime.worker.WorkerInstance
import dev.cem.runtime.worker.WorkerLaunch
import dev.cem.runtime.worker.WorkerListener
import dev.cem.runtime.worker.WorkerScript
import dev.cem.runtime.worker.WorkerSourceArchive
import dev.cem.runtime.worker.WorkerSourceResolver
import java.util.UUID

/** Binds QuickJS to a private Android isolatedProcess service and passes only bounded source snapshots. */
internal class IsolatedQuickJsWorkerBackend(
    context: Context,
    private val sources: WorkerSourceResolver,
    private val timingDiagnostics: Boolean = false,
) : WorkerBackend, WorkerApiBackend {
    private class Session(
        val id: String,
        val request: WorkerLaunch,
        val listener: WorkerListener,
        var archive: ByteArray? = null,
        var startRequested: Boolean = false,
        var startSent: Boolean = false,
        var startFailed: Boolean = false,
        var started: Boolean = false,
        var terminated: Boolean = false,
        var exitReported: Boolean = false,
    )

    private val appContext = context.applicationContext
    private val lock = Any()
    private val sessions = linkedMapOf<String, Session>()
    private val callbacksThread = HandlerThread("cem-worker-backend").apply { start() }
    private val callbacks = Handler(callbacksThread.looper, ::handleCallback)
    private val callbackMessenger = Messenger(callbacks)
    private var remote: Messenger? = null
    private var binding = false
    private var bound = false
    private var closed = false
    @Volatile private var apiBridge: WorkerApiBridge? = null

    override fun bindApiBridge(bridge: WorkerApiBridge?) {
        synchronized(lock) { apiBridge = bridge }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            callbacks.post {
                if (service == null) {
                    failPendingStarts("isolated worker service returned no binder")
                    return@post
                }
                val toStart = synchronized(lock) {
                    if (closed) return@post
                    remote = Messenger(service)
                    binding = false
                    bound = true
                    sessions.values.filter { session ->
                        if (!session.startRequested || session.startSent || session.terminated) false
                        else {
                            session.startSent = true
                            true
                        }
                    }
                }
                toStart.forEach(::sendStart)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            callbacks.post { disconnected("isolated worker process exited", bindingDied = false) }
        }

        override fun onBindingDied(name: ComponentName?) {
            callbacks.post { disconnected("isolated worker binding died", bindingDied = true) }
        }

        override fun onNullBinding(name: ComponentName?) {
            callbacks.post { disconnected("isolated worker service rejected the binding", bindingDied = true) }
        }
    }

    override fun create(request: WorkerLaunch, listener: WorkerListener): WorkerInstance =
        Launch(Session(UUID.randomUUID().toString(), request, listener))

    override fun close() {
        val state = synchronized(lock) {
            if (closed) return
            closed = true
            val service = remote
            val active = sessions.values.toList()
            active.forEach { it.terminated = true }
            Triple(service, active, bound)
        }
        state.second.forEach { session -> sendTerminate(state.first, session.id) }
        if (state.third) runCatching { appContext.unbindService(connection) }
        synchronized(lock) {
            sessions.clear()
            remote = null
            binding = false
            bound = false
        }
        callbacksThread.quitSafely()
    }

    private inner class Launch(private val session: Session) : WorkerInstance {
        override fun start() {
            synchronized(lock) {
                if (closed || session.terminated) return
                if (sessions[session.id] != null) return
                sessions[session.id] = session
                session.startRequested = true
            }
            val script = try {
                sources.resolve(session.request)
            } catch (failure: Throwable) {
                startFailed(session, failure.describe("worker source resolution failed"))
                return
            } ?: run {
                startFailed(session, "worker source is unavailable")
                return
            }
            val archive = try {
                WorkerSourceArchive.encode(script)
            } catch (failure: Throwable) {
                startFailed(session, failure.describe("worker source snapshot is invalid"))
                return
            }
            val service = synchronized(lock) {
                if (closed || session.terminated) return
                session.archive = archive
                remote?.also { if (!session.startSent) session.startSent = true }
            }
            if (service != null) sendStart(session) else bindService()
        }

        override fun deliver(eventId: Long, event: WorkerEvent) {
            val service = synchronized(lock) {
                if (session.terminated || !session.started) null else remote
            }
            if (service == null) {
                session.listener.onEventSettled(
                    eventId,
                    WorkerEventOutcome.RetryableFailure("isolated worker service is unavailable"),
                )
                return
            }
            val message = Message.obtain(null, IsolatedWorkerProtocol.DELIVER).apply {
                data = Bundle().apply {
                    putString(IsolatedWorkerProtocol.KEY_SESSION, session.id)
                    putLong(IsolatedWorkerProtocol.KEY_EVENT_ID, eventId)
                    putString(IsolatedWorkerProtocol.KEY_EVENT_NAME, event.name)
                    putString(IsolatedWorkerProtocol.KEY_EVENT_PAYLOAD, event.payload)
                }
            }
            try {
                service.send(message)
            } catch (_: RemoteException) {
                session.listener.onEventSettled(
                    eventId,
                    WorkerEventOutcome.RetryableFailure("isolated worker delivery failed"),
                )
            }
        }

        override fun terminate() = terminateSession(session)
    }

    private fun bindService() {
        val shouldBind = synchronized(lock) {
            if (closed || bound || binding) false else {
                binding = true
                true
            }
        }
        if (!shouldBind) return
        val intent = Intent(appContext, IsolatedQuickJsWorkerService::class.java)
            .setAction(IsolatedWorkerProtocol.ACTION)
        val success = try {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (_: Exception) {
            false
        }
        if (!success) {
            synchronized(lock) { binding = false }
            failPendingStarts("isolated worker service could not be bound")
        }
    }

    private fun sendStart(session: Session) {
        val service = synchronized(lock) { remote } ?: return
        val archive = synchronized(lock) {
            if (closed || session.terminated || sessions[session.id] !== session) null else session.archive?.copyOf()
        } ?: return
        val apiSurface = try {
            apiBridge?.describe(session.request).orEmpty()
        } catch (_: Throwable) {
            startFailed(session, "worker API surface could not be prepared")
            return
        }
        if (apiSurface.length > WorkerApiLimits.MAX_SURFACE_CHARS) {
            startFailed(session, "worker API surface exceeds its limit")
            return
        }
        var shared: SharedMemory? = null
        try {
            shared = SharedMemory.create("cem-worker-source", archive.size)
            val mapped = shared.mapReadWrite()
            try {
                mapped.put(archive)
            } finally {
                SharedMemory.unmap(mapped)
            }
            check(shared.setProtect(OsConstants.PROT_READ)) { "worker source memory could not be sealed" }
            val data = Bundle().apply {
                putString(IsolatedWorkerProtocol.KEY_SESSION, session.id)
                putParcelable(IsolatedWorkerProtocol.KEY_SOURCE, shared)
                putString(IsolatedWorkerProtocol.KEY_EXTENSION_ID, session.request.installation.installation.extensionId)
                putString(IsolatedWorkerProtocol.KEY_INSTALLATION_ID, session.request.installation.installation.installationId)
                putLong(IsolatedWorkerProtocol.KEY_GENERATION, session.request.installation.generation)
                putString(IsolatedWorkerProtocol.KEY_PROFILE, session.request.profile.value)
                putBoolean(IsolatedWorkerProtocol.KEY_INCOGNITO, session.request.profile.incognito)
                putString(IsolatedWorkerProtocol.KEY_ENTRY_POINT, session.request.entryPoint)
                putString(IsolatedWorkerProtocol.KEY_API_SURFACE, apiSurface)
                putBoolean(IsolatedWorkerProtocol.KEY_TIMING_DIAGNOSTICS, timingDiagnostics)
            }
            val message = Message.obtain(null, IsolatedWorkerProtocol.START).apply {
                this.data = data
                replyTo = callbackMessenger
            }
            val stillCurrent = synchronized(lock) {
                !closed && !session.terminated && sessions[session.id] === session && remote === service
            }
            if (!stillCurrent) return
            service.send(message)
        } catch (failure: Throwable) {
            startFailed(session, failure.describe("isolated worker start failed"))
        } finally {
            runCatching { shared?.close() }
        }
    }

    private fun handleCallback(message: Message): Boolean {
        val data = message.data ?: return true
        val sessionId = data.getString(IsolatedWorkerProtocol.KEY_SESSION).orEmpty()
        val session = synchronized(lock) { sessions[sessionId] } ?: return true
        when (message.what) {
            IsolatedWorkerProtocol.API_REQUEST -> dispatchApiRequest(message, session, data)
            IsolatedWorkerProtocol.STARTED -> {
                val notify = synchronized(lock) {
                    if (session.terminated || session.startFailed || session.exitReported) false
                    else {
                        session.started = true
                        session.archive = null
                        true
                    }
                }
                if (notify) session.listener.onStarted()
            }
            IsolatedWorkerProtocol.START_FAILED -> {
                val reason = boundedReason(data.getString(IsolatedWorkerProtocol.KEY_REASON))
                val notify = synchronized(lock) {
                    if (session.startFailed || session.exitReported) false
                    else {
                        session.startFailed = true
                        session.archive = null
                        true
                    }
                }
                if (notify) session.listener.onStartFailed(reason)
            }
            IsolatedWorkerProtocol.EVENT_SETTLED -> {
                val eventId = data.getLong(IsolatedWorkerProtocol.KEY_EVENT_ID, -1L)
                if (eventId < 0L) return true
                val reason = boundedReason(data.getString(IsolatedWorkerProtocol.KEY_REASON))
                val outcome = when (data.getInt(IsolatedWorkerProtocol.KEY_OUTCOME, -1)) {
                    0 -> WorkerEventOutcome.Completed
                    1 -> WorkerEventOutcome.RetryableFailure(reason)
                    2 -> WorkerEventOutcome.PermanentFailure(reason)
                    else -> WorkerEventOutcome.RetryableFailure("isolated worker returned an invalid outcome")
                }
                if (!session.terminated) session.listener.onEventSettled(eventId, outcome)
            }
            IsolatedWorkerProtocol.EXITED -> {
                val reason = boundedReason(data.getString(IsolatedWorkerProtocol.KEY_REASON))
                val notify = synchronized(lock) {
                    if (session.exitReported) false else {
                        session.exitReported = true
                        if (session.terminated) sessions.remove(session.id)
                        true
                    }
                }
                if (notify) session.listener.onExited(reason)
            }
        }
        return true
    }

    private fun dispatchApiRequest(message: Message, session: Session, data: Bundle) {
        val responseTo = message.replyTo ?: return
        val requestId = data.getLong(IsolatedWorkerProtocol.KEY_API_REQUEST_ID, -1L)
        if (requestId <= 0L) return
        val boundService = synchronized(lock) {
            !closed && !session.terminated && remote?.binder == responseTo.binder
        }
        if (!boundService) return

        val rawRequest = data.getString(IsolatedWorkerProtocol.KEY_API_REQUEST)
        val response = if (rawRequest == null ||
            rawRequest.toByteArray(Charsets.UTF_8).size > WorkerApiLimits.MAX_REQUEST_BYTES
        ) {
            "{\"error\":\"LIMIT_EXCEEDED\"}"
        } else {
            try {
                apiBridge?.dispatch(session.request, rawRequest) ?: "{\"error\":\"API_UNAVAILABLE\"}"
            } catch (_: Throwable) {
                "{\"error\":\"API_UNAVAILABLE\"}"
            }
        }.let { value ->
            if (value.toByteArray(Charsets.UTF_8).size <= WorkerApiLimits.MAX_REPLY_BYTES) value
            else "{\"error\":\"LIMIT_EXCEEDED\"}"
        }
        val reply = Message.obtain(null, IsolatedWorkerProtocol.API_RESULT).apply {
            this.data = Bundle().apply {
                putString(IsolatedWorkerProtocol.KEY_SESSION, session.id)
                putLong(IsolatedWorkerProtocol.KEY_API_REQUEST_ID, requestId)
                putString(IsolatedWorkerProtocol.KEY_API_REPLY, response)
            }
        }
        runCatching { responseTo.send(reply) }
    }

    private fun startFailed(session: Session, reason: String) {
        val notify = synchronized(lock) {
            if (session.startFailed || session.terminated) false else {
                session.startFailed = true
                session.archive = null
                true
            }
        }
        if (notify) session.listener.onStartFailed(boundedReason(reason))
    }

    private fun terminateSession(session: Session) {
        val state = synchronized(lock) {
            if (session.terminated) return
            session.terminated = true
            val removeNow = session.startFailed || session.exitReported || remote == null
            if (removeNow) sessions.remove(session.id)
            remote to removeNow
        }
        sendTerminate(state.first, session.id)
    }

    private fun sendTerminate(service: Messenger?, sessionId: String) {
        if (service == null) return
        val message = Message.obtain(null, IsolatedWorkerProtocol.TERMINATE).apply {
            data = Bundle().apply { putString(IsolatedWorkerProtocol.KEY_SESSION, sessionId) }
        }
        runCatching { service.send(message) }
    }

    private fun failPendingStarts(reason: String) {
        val pending = synchronized(lock) {
            sessions.values.filter { it.startRequested && !it.startSent && !it.terminated }
        }
        pending.forEach { startFailed(it, reason) }
    }

    private fun disconnected(reason: String, bindingDied: Boolean) {
        val state = synchronized(lock) {
            remote = null
            if (bindingDied) {
                binding = false
                bound = false
            }
            sessions.values.filter { !it.terminated && !it.exitReported }.also { active ->
                active.forEach { it.exitReported = true }
            }
        }
        if (bindingDied) runCatching { appContext.unbindService(connection) }
        state.forEach { it.listener.onExited(reason) }
    }

    private fun boundedReason(reason: String?): String =
        reason.orEmpty().replace('\n', ' ').take(IsolatedWorkerProtocol.MAX_REASON_CHARS)

    private fun Throwable.describe(fallback: String): String =
        message?.takeIf { it.isNotBlank() }?.replace('\n', ' ')
            ?.take(IsolatedWorkerProtocol.MAX_REASON_CHARS) ?: fallback
}
