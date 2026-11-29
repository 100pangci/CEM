package dev.cem.bridge.cdp

import kotlinx.serialization.json.JsonElement

/**
 * Typed failures produced by [CdpClient].
 *
 * Every failure is terminal for a call, and most connection-level failures are
 * terminal for the client as well. None of these errors trigger a retry: a
 * command is sent at most once.
 */
sealed class CdpException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** The client was closed locally. */
    class Closed : CdpException("CDP client is closed")

    /** The transport closed or failed. */
    class Disconnected(val detail: String?, cause: Throwable? = null) : CdpException(
        if (detail.isNullOrBlank()) "CDP transport disconnected" else "CDP transport disconnected: $detail",
        cause,
    )

    /** No response arrived before the local deadline. The request may still complete remotely. */
    class Timeout(
        val requestId: Long,
        val method: String,
        val timeoutMillis: Long,
    ) : CdpException("CDP request $requestId ($method) timed out after $timeoutMillis ms")

    /** Too many requests were in flight for this client. */
    class PendingLimit(val limit: Int) : CdpException("Too many pending CDP requests (limit $limit)")

    /** The bounded inbound frame queue overflowed; the connection is no longer trustworthy. */
    class InboundQueueFull(val limit: Int) : CdpException("Inbound CDP frame queue exceeded $limit frames")

    /** The cumulative character budget for queued inbound frames was exceeded. */
    class InboundBudgetExceeded(val usedChars: Long, val limitChars: Long) : CdpException(
        "Inbound CDP frame queue would use $usedChars chars, limit is $limitChars",
    )

    /** A frame exceeded the configured character limit. */
    class FrameTooLarge(
        val direction: Direction,
        val size: Int,
        val limit: Int,
    ) : CdpException("$direction CDP frame is $size chars, limit is $limit") {
        enum class Direction { OUTBOUND, INBOUND }
    }

    /** The transport rejected a frame or threw while sending it. */
    class TransportFailure(val detail: String, cause: Throwable? = null) :
        CdpException("CDP transport failure: $detail", cause)

    /** The peer violated the expected CDP envelope or the connection lost framing integrity. */
    class ProtocolViolation(val detail: String) : CdpException("CDP protocol violation: $detail")

    /** A structured error returned by the CDP endpoint. */
    class Remote(
        val code: Int,
        val remoteMessage: String,
        val data: JsonElement? = null,
    ) : CdpException("CDP error $code: $remoteMessage")

    /** A target session was detached; pending calls routed to it were failed. */
    class SessionClosed(val sessionId: String) : CdpException("CDP session is closed: $sessionId")

    /** An argument was invalid before any frame was sent. */
    class InvalidArgument(val detail: String) : CdpException("Invalid CDP request: $detail")
}
