package dev.cem.bridge.cdp

import kotlinx.serialization.json.JsonObject

/**
 * Handle for one logical CDP session.
 *
 * The caller supplies the server-assigned session ID after observing attachment
 * (for example `Target.attachedToTarget`). Creating this handle does not send
 * an attach command, and [detach] does not send a detach command; it only makes
 * the local routing state explicit.
 *
 * Events are filtered by the envelope `sessionId`. Events emitted on a parent
 * session (including `Target.detachedFromTarget`) remain visible through a
 * client-level listener.
 */
class CdpSession internal constructor(
    val id: String,
    private val client: CdpClient,
) : AutoCloseable {
    /** Sends a command routed to this session. */
    suspend fun send(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutMillis: Long = client.defaultTimeoutMillis,
    ): JsonObject = client.send(method, params, id, timeoutMillis)

    /** Adds a listener that only observes events whose envelope carries this session ID. */
    fun addEventListener(listener: (CdpEvent) -> Unit): AutoCloseable =
        client.addEventListener { event ->
            if (event.sessionId == id) listener(event)
        }

    /** True after the session was detached explicitly or by `Target.detachedFromTarget`. */
    val isDetached: Boolean get() = client.isSessionDetached(id)

    /**
     * Fails pending calls for this session and rejects new calls routed to it.
     * The target/browser is not contacted; send the appropriate CDP command
     * yourself if the remote session should also be closed.
     */
    fun detach(): Int = client.closeSession(id)

    override fun close() {
        detach()
    }
}
