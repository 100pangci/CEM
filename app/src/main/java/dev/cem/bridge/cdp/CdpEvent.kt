package dev.cem.bridge.cdp

import kotlinx.serialization.json.JsonObject

/**
 * One CDP event frame.
 *
 * [sessionId] is copied from the envelope (never inferred from [params]), so a
 * listener can attribute the event to the session that actually produced it.
 * The client does not merge events from different sessions.
 */
data class CdpEvent(
    val sessionId: String?,
    val method: String,
    val params: JsonObject?,
)
