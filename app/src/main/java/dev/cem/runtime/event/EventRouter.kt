package dev.cem.runtime.event

import dev.cem.runtime.ApiEvent
import dev.cem.runtime.RuntimeEndpoint
import kotlinx.serialization.json.JsonArray

/**
 * One trusted candidate destination for a runtime-initiated event.
 *
 * The runtime builds these from its own endpoint table after resolving the current
 * installation revision. [live] must include the authenticated lease state; [permits] must
 * consult the unified permission manager for the event's API permission. Neither value is ever
 * derived from page or extension payloads.
 */
internal data class EventTarget(
    val endpoint: RuntimeEndpoint,
    val live: Boolean,
    val permits: (String?) -> Boolean = { true },
)

/**
 * Single fan-out point for asynchronous runtime events.
 *
 * This class owns no transport and no identity mapping. It only applies liveness and permission
 * filters to an already-authenticated target snapshot, caps fan-out, and rejects malformed event
 * names. Host adapters remain responsible for delivering the returned [ApiEvent]s to the
 * corresponding execution contexts.
 */
internal class EventRouter(private val maxFanout: Int = MAX_FANOUT) {
    init {
        require(maxFanout in 1..MAX_FANOUT) { "maxFanout must be in 1..$MAX_FANOUT" }
    }

    /**
     * Routes one event to every live, permitted target, preserving insertion order.
     *
     * [permission] is checked by the permission manager through [EventTarget.permits]. A null
     * permission means the API itself is not permission-gated; liveness and installation
     * generation checks still apply.
     */
    fun broadcast(
        name: String,
        arguments: JsonArray,
        permission: String?,
        targets: Collection<EventTarget>,
    ): List<ApiEvent> {
        requireValidName(name)
        if (targets.isEmpty()) return emptyList()
        val routed = ArrayList<ApiEvent>(minOf(targets.size, maxFanout))
        for (target in targets) {
            if (routed.size >= maxFanout) break
            if (!target.live) continue
            if (permission != null && !target.permits(permission)) continue
            routed += ApiEvent(target.endpoint, name, arguments)
        }
        return routed
    }

    /** Routes one event to exactly one already-authorized target. */
    fun direct(target: EventTarget?, name: String, arguments: JsonArray): List<ApiEvent> {
        requireValidName(name)
        if (target == null || !target.live) return emptyList()
        return listOf(ApiEvent(target.endpoint, name, arguments))
    }

    private fun requireValidName(name: String) {
        require(name.isNotEmpty() && name.length <= MAX_NAME_CHARS) { "invalid event name" }
        require(name.none { it.isISOControl() }) { "event name must not contain control characters" }
    }

    private companion object {
        const val MAX_FANOUT = 512
        const val MAX_NAME_CHARS = 128
    }
}
