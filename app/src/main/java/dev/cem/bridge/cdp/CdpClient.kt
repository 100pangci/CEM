package dev.cem.bridge.cdp

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * CDP client over an already-authorized [CdpTransport].
 *
 * The client implements request/response correlation, explicit session routing,
 * local timeouts, cancellation, bounded pending concurrency, bounded inbound
 * queueing, typed errors, and ordered event delivery. It performs no I/O setup,
 * no target attachment, and no extension or page logic.
 *
 * Automatic reconnect is intentionally not implemented. A transport close or
 * protocol violation is terminal: pending calls fail with a typed
 * [CdpException], no frame is replayed, and the caller must construct a new
 * client over a new transport and explicitly re-establish only the state it can
 * prove is still valid. A timeout or cancellation also never retransmits a
 * command; late responses are ignored.
 *
 * Event listeners run serially on the client dispatcher. They must not block,
 * and they must not wait for a response from this client on the same thread.
 */
class CdpClient(
    private val transport: CdpTransport,
    val config: Config = Config(),
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AutoCloseable {
    data class Config(
        val defaultTimeoutMillis: Long = 15_000,
        val maxPendingRequests: Int = 128,
        val inboundFrameCapacity: Int = 64,
        val maxInboundFrameChars: Int = 1 * 1024 * 1024,
        val maxQueuedInboundChars: Long = 2L * 1024 * 1024,
        val maxOutboundFrameChars: Int = 1 * 1024 * 1024,
        val maxJsonDepth: Int = 128,
        val maxDetachedSessions: Int = 256,
    ) {
        init {
            require(defaultTimeoutMillis > 0) { "defaultTimeoutMillis must be positive" }
            require(maxPendingRequests > 0) { "maxPendingRequests must be positive" }
            require(inboundFrameCapacity > 0) { "inboundFrameCapacity must be positive" }
            require(maxInboundFrameChars > 0) { "maxInboundFrameChars must be positive" }
            require(maxQueuedInboundChars >= maxInboundFrameChars) {
                "maxQueuedInboundChars must admit at least one max-sized frame"
            }
            require(maxOutboundFrameChars > 0) { "maxOutboundFrameChars must be positive" }
            require(maxJsonDepth > 0) { "maxJsonDepth must be positive" }
            require(maxDetachedSessions > 0) { "maxDetachedSessions must be positive" }
        }
    }

    private class Pending(
        val sessionId: String?,
        val response: CompletableDeferred<JsonObject>,
    )

    private sealed interface ParsedResponse {
        data class Success(val result: JsonObject) : ParsedResponse

        data class Failure(val error: CdpException) : ParsedResponse
    }

    private val lock = Any()
    private val pending = LinkedHashMap<Long, Pending>()
    private val detachedSessions = LinkedHashSet<String>()
    private val eventListeners = ArrayList<(CdpEvent) -> Unit>()
    private val closeListeners = ArrayList<(CdpException) -> Unit>()
    private val sequence = AtomicLong(1)
    private val slots = Semaphore(config.maxPendingRequests)
    private val outbound = Mutex()
    private val inbound = Channel<String>(config.inboundFrameCapacity)
    private val queuedInboundChars = AtomicLong(0)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    @Volatile
    private var open = true

    @Volatile
    private var terminalError: CdpException? = null

    init {
        scope.launch {
            try {
                for (frame in inbound) {
                    queuedInboundChars.addAndGet(-frame.length.toLong())
                    if (!open) break
                    handleFrame(frame)
                }
            } catch (_: CancellationException) {
                // Normal shutdown; terminate() has already failed pending calls.
            } catch (violation: CdpException.ProtocolViolation) {
                terminate(violation, closeTransport = true)
            } catch (failure: Exception) {
                terminate(
                    CdpException.ProtocolViolation("frame handling failed: ${failure.javaClass.simpleName}"),
                    closeTransport = true,
                )
            }
        }
        try {
            transport.start(object : CdpTransport.Listener {
                override fun onFrame(frame: String) {
                    acceptFrame(frame)
                }

                override fun onClosed(detail: String?, cause: Throwable?) {
                    terminate(CdpException.Disconnected(detail, cause), closeTransport = false)
                }
            })
        } catch (failure: Exception) {
            val error = CdpException.TransportFailure("transport start failed", failure)
            terminate(error, closeTransport = true)
            throw error
        }
    }

    val isOpen: Boolean get() = open

    internal val defaultTimeoutMillis: Long get() = config.defaultTimeoutMillis

    /**
     * Sends one command and suspends until the correlated response arrives.
     *
     * [sessionId] is copied verbatim into the envelope. The call fails with a
     * typed [CdpException] on timeout, cancellation, transport failure,
     * session detach, client shutdown, or a remote CDP error. It is sent at
     * most once.
     */
    suspend fun send(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        sessionId: String? = null,
        timeoutMillis: Long = config.defaultTimeoutMillis,
    ): JsonObject {
        validateMethod(method)
        validateSessionId(sessionId)
        if (timeoutMillis <= 0) throw CdpException.InvalidArgument("timeoutMillis must be positive")
        if (!open) throw terminalError ?: CdpException.Closed()
        if (!slots.tryAcquire()) {
            // A terminal client takes precedence over a capacity error.
            synchronized(lock) { ensureOpenLocked() }
            throw CdpException.PendingLimit(config.maxPendingRequests)
        }

        var requestId: Long? = null
        try {
            val id = nextRequestId()
            requestId = id
            val frame = encodeRequest(id, method, params, sessionId)
            if (frame.length > config.maxOutboundFrameChars) {
                throw CdpException.FrameTooLarge(
                    CdpException.FrameTooLarge.Direction.OUTBOUND,
                    frame.length,
                    config.maxOutboundFrameChars,
                )
            }
            val response = CompletableDeferred<JsonObject>()
            val request = Pending(sessionId, response)
            synchronized(lock) {
                ensureOpenLocked()
                if (sessionId != null && detachedSessions.contains(sessionId)) {
                    throw CdpException.SessionClosed(sessionId)
                }
                pending[id] = request
            }

            val result = withTimeoutOrNull(timeoutMillis) {
                val transportError = outbound.withLock {
                    val stillPending = synchronized(lock) {
                        open && pending[id] === request
                    }
                    if (!stillPending) {
                        null
                    } else {
                        try {
                            if (transport.send(frame)) {
                                null
                            } else {
                                CdpException.TransportFailure("transport rejected the frame")
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            CdpException.TransportFailure("transport send failed", failure)
                        }
                    }
                }
                if (transportError != null) failPending(id, transportError)
                response.await()
            }
            return result ?: throw CdpException.Timeout(id, method, timeoutMillis)
        } finally {
            requestId?.let { removePending(it) }
            slots.release()
        }
    }

    /** Adds a listener for every event frame, including events on child sessions. */
    fun addEventListener(listener: (CdpEvent) -> Unit): AutoCloseable =
        synchronized(lock) {
            ensureOpenLocked()
            eventListeners += listener
            CdpSubscription { synchronized(lock) { eventListeners.remove(listener) } }
        }

    /**
     * Adds a listener invoked exactly once when this client becomes terminal.
     * If the client is already closed, the listener is invoked synchronously
     * with the terminal cause and the returned subscription is a no-op.
     */
    fun addCloseListener(listener: (CdpException) -> Unit): AutoCloseable {
        var terminal: CdpException? = null
        val subscription = synchronized(lock) {
            if (open) {
                closeListeners += listener
                CdpSubscription { synchronized(lock) { closeListeners.remove(listener) } }
            } else {
                terminal = terminalError ?: CdpException.Closed()
                CdpSubscription {}
            }
        }
        terminal?.let { error ->
            try {
                listener(error)
            } catch (_: Throwable) {
                // A close listener cannot change terminal state.
            }
        }
        return subscription
    }

    /** Creates a handle that routes commands to [sessionId] and filters its events. */
    fun session(sessionId: String): CdpSession {
        validateSessionId(sessionId)
        return CdpSession(sessionId, this)
    }

    /**
     * Fails pending calls for [sessionId] and rejects new calls routed to it.
     * This is local routing only; no CDP command is sent.
     */
    fun closeSession(sessionId: String): Int {
        if (sessionId.isEmpty()) throw CdpException.InvalidArgument("sessionId must not be empty")
        validateSessionId(sessionId)
        return detachSession(sessionId)
    }

    internal fun isSessionDetached(sessionId: String): Boolean =
        synchronized(lock) { !open || detachedSessions.contains(sessionId) }

    override fun close() {
        terminate(CdpException.Closed(), closeTransport = true)
    }

    private fun acceptFrame(frame: String) {
        if (!open) return
        if (frame.length > config.maxInboundFrameChars) {
            terminate(
                CdpException.FrameTooLarge(
                    CdpException.FrameTooLarge.Direction.INBOUND,
                    frame.length,
                    config.maxInboundFrameChars,
                ),
                closeTransport = true,
            )
            return
        }
        if (!hasBoundedDepth(frame)) {
            terminate(
                CdpException.ProtocolViolation("JSON nesting exceeds ${config.maxJsonDepth}"),
                closeTransport = true,
            )
            return
        }
        val totalQueuedChars = queuedInboundChars.addAndGet(frame.length.toLong())
        if (totalQueuedChars > config.maxQueuedInboundChars) {
            queuedInboundChars.addAndGet(-frame.length.toLong())
            terminate(
                CdpException.InboundBudgetExceeded(totalQueuedChars, config.maxQueuedInboundChars),
                closeTransport = true,
            )
            return
        }
        if (inbound.trySend(frame).isFailure) {
            queuedInboundChars.addAndGet(-frame.length.toLong())
            if (open) {
                terminate(CdpException.InboundQueueFull(config.inboundFrameCapacity), closeTransport = true)
            }
        }
    }

    /**
     * Rejects excessive nesting before the JSON library recurses. This scanner
     * only tracks string and escape state; the real parser remains responsible
     * for all syntax validation.
     */
    private fun hasBoundedDepth(frame: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (character in frame) {
            if (inString) {
                if (escaped) {
                    escaped = false
                } else {
                    when (character) {
                        '\\' -> escaped = true
                        '"' -> inString = false
                    }
                }
            } else {
                when (character) {
                    '"' -> inString = true
                    '{', '[' -> {
                        depth++
                        if (depth > config.maxJsonDepth) return false
                    }

                    '}', ']' -> depth--
                }
            }
        }
        return true
    }

    private fun handleFrame(frame: String) {
        val parsed = try {
            Json.parseToJsonElement(frame)
        } catch (failure: IllegalArgumentException) {
            throw CdpException.ProtocolViolation("malformed JSON: ${failure.message}")
        }
        val envelope = parsed as? JsonObject
            ?: throw CdpException.ProtocolViolation("frame is not a JSON object")
        val hasId = envelope.containsKey("id")
        val hasMethod = envelope.containsKey("method")
        when {
            hasId && hasMethod -> throw CdpException.ProtocolViolation("frame has both id and method")
            hasId -> handleResponse(envelope)
            hasMethod -> handleEvent(envelope)
            else -> throw CdpException.ProtocolViolation("frame has neither id nor method")
        }
    }

    private fun handleResponse(envelope: JsonObject) {
        val idPrimitive = envelope["id"] as? JsonPrimitive
            ?: throw CdpException.ProtocolViolation("response id is not a JSON primitive")
        if (idPrimitive.isString) {
            throw CdpException.ProtocolViolation("response id is not a number")
        }
        val id = idPrimitive.longOrNull
            ?: throw CdpException.ProtocolViolation("response id is not an integer")
        if (id <= 0) throw CdpException.ProtocolViolation("response id is not positive")

        val request = synchronized(lock) { pending[id] } ?: return
        val responseSession = when (val session = envelope["sessionId"]) {
            null, JsonNull -> null
            is JsonPrimitive -> {
                if (!session.isString) throw CdpException.ProtocolViolation("response sessionId is not a string")
                session.content
            }

            else -> throw CdpException.ProtocolViolation("response sessionId is not a string")
        }
        if (responseSession != null && responseSession != request.sessionId) {
            throw CdpException.ProtocolViolation("response sessionId does not match request $id")
        }

        val outcome = parseResponse(envelope, id)
        val removed = synchronized(lock) {
            if (pending[id] === request) pending.remove(id) else null
        } ?: return
        when (outcome) {
            is ParsedResponse.Success -> removed.response.complete(outcome.result)
            is ParsedResponse.Failure -> removed.response.completeExceptionally(outcome.error)
        }
    }

    private fun parseResponse(envelope: JsonObject, id: Long): ParsedResponse {
        val hasError = envelope.containsKey("error")
        val hasResult = envelope.containsKey("result")
        if (hasError && hasResult) {
            throw CdpException.ProtocolViolation("response $id has both result and error")
        }
        if (hasError) {
            val error = envelope["error"] as? JsonObject
                ?: throw CdpException.ProtocolViolation("response $id error is not an object")
            val codePrimitive = error["code"] as? JsonPrimitive
                ?: throw CdpException.ProtocolViolation("response $id error code is missing")
            if (codePrimitive.isString) {
                throw CdpException.ProtocolViolation("response $id error code is not a number")
            }
            val code = codePrimitive.intOrNull
                ?: throw CdpException.ProtocolViolation("response $id error code is not an integer")
            val remoteMessage = error["message"].stringValue()
                ?: throw CdpException.ProtocolViolation("response $id error message is not a string")
            return ParsedResponse.Failure(CdpException.Remote(code, remoteMessage, error["data"]))
        }
        val result = envelope["result"] ?: JsonObject(emptyMap())
        val objectResult = result as? JsonObject
            ?: throw CdpException.ProtocolViolation("response $id result is not an object")
        return ParsedResponse.Success(objectResult)
    }

    private fun handleEvent(envelope: JsonObject) {
        val method = envelope["method"].stringValue()
            ?: throw CdpException.ProtocolViolation("event method is not a string")
        if (method.isBlank() || method.length > 256) {
            throw CdpException.ProtocolViolation("event method is invalid")
        }
        val sessionId = when (val session = envelope["sessionId"]) {
            null, JsonNull -> null
            is JsonPrimitive -> {
                if (!session.isString) throw CdpException.ProtocolViolation("event sessionId is not a string")
                session.content
            }

            else -> throw CdpException.ProtocolViolation("event sessionId is not a string")
        }
        val params = when (val value = envelope["params"]) {
            null, JsonNull -> null
            is JsonObject -> value
            else -> throw CdpException.ProtocolViolation("event params is not an object")
        }
        if (method == "Target.detachedFromTarget") {
            val detached = params?.get("sessionId")
            if (detached != null) {
                val detachedId = detached.stringValue()
                    ?: throw CdpException.ProtocolViolation("Target.detachedFromTarget sessionId is not a string")
                if (detachedId.isEmpty()) {
                    throw CdpException.ProtocolViolation("Target.detachedFromTarget sessionId is empty")
                }
                detachSession(detachedId)
            }
        }
        deliverEvent(CdpEvent(sessionId, method, params))
    }

    private fun deliverEvent(event: CdpEvent) {
        val listeners = synchronized(lock) {
            if (!open) return
            eventListeners.toList()
        }
        for (listener in listeners) {
            if (!open) return
            try {
                listener(event)
            } catch (_: Throwable) {
                // A listener cannot break correlation or later delivery.
            }
        }
    }

    private fun detachSession(sessionId: String): Int {
        val failed = ArrayList<Pending>()
        synchronized(lock) {
            if (!open) return 0
            if (!detachedSessions.add(sessionId)) return 0
            while (detachedSessions.size > config.maxDetachedSessions) {
                val oldest = detachedSessions.iterator()
                oldest.next()
                oldest.remove()
            }
            val iterator = pending.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.value.sessionId == sessionId) {
                    failed += entry.value
                    iterator.remove()
                }
            }
        }
        for (request in failed) {
            request.response.completeExceptionally(CdpException.SessionClosed(sessionId))
        }
        return failed.size
    }

    private fun failPending(id: Long, error: CdpException) {
        val request = synchronized(lock) { pending.remove(id) } ?: return
        request.response.completeExceptionally(error)
    }

    private fun removePending(id: Long) {
        synchronized(lock) { pending.remove(id) }
    }

    private fun terminate(error: CdpException, closeTransport: Boolean) {
        var failed: List<Pending> = emptyList()
        var callbacks: List<(CdpException) -> Unit> = emptyList()
        synchronized(lock) {
            if (!open) return
            open = false
            terminalError = error
            failed = pending.values.toList()
            pending.clear()
            detachedSessions.clear()
            callbacks = closeListeners.toList()
            closeListeners.clear()
            eventListeners.clear()
        }
        for (request in failed) {
            request.response.completeExceptionally(error)
        }
        inbound.close()
        scope.cancel()
        if (closeTransport) {
            try {
                transport.close()
            } catch (_: Exception) {
                // The client is already terminal; close failures are not actionable.
            }
        }
        for (callback in callbacks) {
            try {
                callback(error)
            } catch (_: Throwable) {
                // A close listener cannot change terminal state.
            }
        }
    }

    private fun ensureOpenLocked() {
        if (!open) throw terminalError ?: CdpException.Closed()
    }

    private fun nextRequestId(): Long {
        val id = sequence.getAndIncrement()
        if (id <= 0) throw CdpException.InvalidArgument("request id space exhausted")
        return id
    }

    private fun encodeRequest(
        id: Long,
        method: String,
        params: JsonObject,
        sessionId: String?,
    ): String = buildJsonObject {
        put("id", id)
        put("method", method)
        put("params", params)
        if (sessionId != null) put("sessionId", sessionId)
    }.toString()

    private fun validateMethod(method: String) {
        if (method.isEmpty()) throw CdpException.InvalidArgument("method must not be empty")
        if (method.length > 256) throw CdpException.InvalidArgument("method is too long")
        for (character in method) {
            if (character <= ' ' || character == '\u007f' || character == '"' || character == '\\') {
                throw CdpException.InvalidArgument("method contains an invalid character")
            }
        }
    }

    private fun validateSessionId(sessionId: String?) {
        if (sessionId == null) return
        if (sessionId.isEmpty()) throw CdpException.InvalidArgument("sessionId must not be empty")
        if (sessionId.length > 1024) throw CdpException.InvalidArgument("sessionId is too long")
        for (character in sessionId) {
            if (character < ' ' || character == '\u007f') {
                throw CdpException.InvalidArgument("sessionId contains a control character")
            }
        }
    }

    private fun JsonElement?.stringValue(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content
}
