package dev.cem.bridge.cdp

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** In-process transport. It never opens a network connection or starts a browser. */
internal class FakeCdpTransport : CdpTransport {
    private val lock = Any()
    private val frames = ArrayList<JsonObject>()
    private var listener: CdpTransport.Listener? = null
    private var closeCount = 0
    private var closed = false

    @Volatile
    var onSend: ((JsonObject) -> Unit)? = null

    override fun start(listener: CdpTransport.Listener) {
        synchronized(lock) {
            check(this.listener == null) { "transport already started" }
            this.listener = listener
        }
    }

    override suspend fun send(frame: String): Boolean {
        val parsed = Json.parseToJsonElement(frame) as JsonObject
        val callback: ((JsonObject) -> Unit)?
        synchronized(lock) {
            if (closed) return false
            frames += parsed
            callback = onSend
        }
        callback?.invoke(parsed)
        return true
    }

    override fun close() {
        synchronized(lock) {
            closeCount++
            closed = true
        }
    }

    val sentFrames: List<JsonObject>
        get() = synchronized(lock) { frames.toList() }

    val transportCloseCount: Int
        get() = synchronized(lock) { closeCount }

    fun emit(value: JsonElement) = emitRaw(value.toString())

    fun emitRaw(frame: String) {
        val current = synchronized(lock) { listener } ?: error("transport not started")
        current.onFrame(frame)
    }

    fun disconnect(detail: String? = "peer closed", cause: Throwable? = null) {
        val current = synchronized(lock) { listener } ?: error("transport not started")
        current.onClosed(detail, cause)
    }
}

internal fun JsonObject.longValue(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

internal fun JsonObject.stringValue(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun response(
    id: Long,
    result: JsonObject = JsonObject(emptyMap()),
    sessionId: String? = null,
): JsonObject = buildJsonObject {
    put("id", id)
    put("result", result)
    if (sessionId != null) put("sessionId", sessionId)
}

internal fun errorResponse(
    id: Long,
    code: Int,
    message: String,
    data: JsonElement? = null,
    sessionId: String? = null,
): JsonObject = buildJsonObject {
    put("id", id)
    put(
        "error",
        buildJsonObject {
            put("code", code)
            put("message", message)
            if (data != null) put("data", data)
        },
    )
    if (sessionId != null) put("sessionId", sessionId)
}

internal fun event(
    method: String,
    params: JsonObject? = null,
    sessionId: String? = null,
): JsonObject = buildJsonObject {
    put("method", method)
    if (params != null) put("params", params)
    if (sessionId != null) put("sessionId", sessionId)
}

internal suspend fun awaitFrames(
    transport: FakeCdpTransport,
    count: Int,
    timeoutMillis: Long = 2_000,
) {
    withTimeout(timeoutMillis) {
        while (transport.sentFrames.size < count) delay(1)
    }
}

internal suspend fun <T : Throwable> expectFailure(type: Class<T>, block: suspend () -> Unit): T {
    try {
        block()
    } catch (failure: Throwable) {
        if (type.isInstance(failure)) return checkNotNull(type.cast(failure))
        throw failure
    }
    throw AssertionError("Expected ${type.simpleName}")
}
