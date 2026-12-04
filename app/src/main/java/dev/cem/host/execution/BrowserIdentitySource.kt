package dev.cem.host.execution

import dev.cem.contract.InstallationRef
import dev.cem.contract.World
import dev.cem.contract.requireContextId
import dev.cem.host.BrowserSessionKey
import dev.cem.host.HostDocumentKey
import dev.cem.host.HostExecutionContextKey
import dev.cem.host.HostFrameKey
import dev.cem.runtime.manifest.RunAt
import java.util.UUID

/** An authenticated browser attachment; a target ID alone is not an attachment. */
internal data class BrowserTargetSession(
    val connection: UUID,
    val targetId: String,
    val sessionId: String,
) {
    init {
        requireContextId("targetId", targetId)
        requireContextId("sessionId", sessionId)
    }

    override fun toString() = "BrowserTargetSession(<opaque>)"
}

/** A joint browser observation, not an identifier inferred from matching URLs or titles.
 * [activation] is fresh on an observed reactivation even if the native document survives (BFCache).
 */
internal data class BrowserDocumentEvidence(
    val document: HostDocumentKey,
    val targetSession: BrowserTargetSession,
    val frameId: String,
    val activation: UUID,
    val stableProfileId: UUID,
    val url: String,
    val isMainFrame: Boolean,
) {
    init { requireContextId("frameId", frameId) }
    override fun toString() = "BrowserDocumentEvidence(<opaque>)"
}

/** An installation-specific world observed by the same browser identity source. */
internal data class BrowserContextEvidence(
    val context: HostExecutionContextKey,
    val targetSession: BrowserTargetSession,
    val frameId: String,
    val activation: UUID,
    val installation: InstallationRef,
    val world: World,
) {
    init { requireContextId("uniqueContext", context.uniqueContext) }
    override fun toString() = "BrowserContextEvidence(<opaque>)"
}

/**
 * Trust root supplied by a verified browser backend. There is deliberately no Play Chrome
 * implementation yet. A backend must read independently authenticated browser state, own the
 * existing connection, and serialize these non-blocking lookups with lifecycle invalidation and
 * context-targeted browser operations. It must return null for unverified or no longer active
 * documents (including non-primary, cached, prerendered or detached documents).
 *
 * Consumers must never implement this from page input, a management Binder session alone,
 * arbitrary CDP targets, fixed world numbers, matching URLs/titles, or OS process identity alone.
 */
internal interface BrowserIdentitySource {
    val browser: BrowserSessionKey
    val connection: UUID

    fun activeDocument(frame: HostFrameKey): BrowserDocumentEvidence?
    fun isAtPhase(document: BrowserDocumentEvidence, timing: RunAt): Boolean
    fun isolatedContext(frame: HostFrameKey, installation: InstallationRef): BrowserContextEvidence?
}
