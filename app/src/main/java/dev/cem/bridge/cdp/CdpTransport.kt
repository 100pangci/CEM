package dev.cem.bridge.cdp

/**
 * Message transport for the CDP client.
 *
 * The caller owns authorization, endpoint selection, connection establishment
 * and teardown. [CdpClient] never opens a socket, resolves an address, talks to
 * ADB, starts Chrome, or performs authentication; it only frames CDP messages
 * for this already-authorized transport.
 *
 * The client serializes outbound [send] calls with a mutex, so an implementation
 * does not need to support concurrent writes. Listener callbacks may arrive on
 * any thread and must not block; `onFrame` only enqueues into a bounded queue.
 * [send] must be cancellation-safe: if the caller is cancelled or times out,
 * do not retry or replay the frame. [close] must be idempotent.
 */
interface CdpTransport {
    /** Registers the single listener for this transport. Called once by the client. */
    fun start(listener: Listener)

    /**
     * Writes one complete CDP JSON frame.
     *
     * Returns false when the frame was not accepted (for example, an already
     * closed transport). Returning false must not be used for a retryable
     * partial write; the client surfaces it as a typed transport failure and
     * never replays the command.
     */
    suspend fun send(frame: String): Boolean

    /** Closes the underlying transport. Must be idempotent. */
    fun close()

    interface Listener {
        /** Called for each complete text frame. The text must be one JSON document. */
        fun onFrame(frame: String)

        /** Called at most once when the transport is gone. */
        fun onClosed(detail: String? = null, cause: Throwable? = null)
    }
}
