package dev.cem.host

import java.util.UUID

// Local process-scoped identifiers; none of these values is a Chrome native pointer.
@JvmInline internal value class BrowserSessionKey(val value: UUID)
internal data class ProfileKey(val browser: BrowserSessionKey, val partition: UUID, val offTheRecord: Boolean)
internal data class TabKey(val profile: ProfileKey, val hostTabId: Int, val incarnation: UUID)
internal data class ContentsKey(val tab: TabKey, val incarnation: UUID)
internal data class FrameHostId(val childId: Int, val routingId: Int)
internal data class FrameKey(val contents: ContentsKey, val hostId: FrameHostId)

// Intentionally not constructed by the Java adapter. A Page or RFH correlation cannot serve as a
// document or execution authority, even if it looks unique in the observed navigation sequence.
internal data class DocumentKey(val frame: FrameKey, val hostDocumentToken: UUID)
internal data class ExecutionContextKey(val document: DocumentKey, val connection: UUID, val uniqueContext: String)

internal enum class HostCapability {
    TAB_LIFECYCLE, TARGET_IDENTITY, DOCUMENT_IDENTITY, PROFILE_IDENTITY, FRAME_LIFECYCLE,
    ISOLATED_EXECUTION, MULTIPLE_ISOLATED_WORLDS,
    AUTHENTICATED_MESSAGING, DOCUMENT_START, DOCUMENT_END, DOCUMENT_IDLE, INTERNAL_CDP, NETWORK_INTERCEPTION,
}

internal data class VerifiedScope(val build: String, val scope: String, val evidence: String)

internal class HostCapabilities private constructor(private val enabled: Map<HostCapability, VerifiedScope>) {
    operator fun get(capability: HostCapability): VerifiedScope? = enabled[capability]
    fun supports(vararg capabilities: HostCapability): Boolean = capabilities.all { it in enabled }
    val productionExecutionReady: Boolean
        get() = supports(
            HostCapability.INTERNAL_CDP,
            HostCapability.TARGET_IDENTITY,
            HostCapability.DOCUMENT_IDENTITY,
            HostCapability.PROFILE_IDENTITY,
            HostCapability.FRAME_LIFECYCLE,
            HostCapability.ISOLATED_EXECUTION,
            HostCapability.MULTIPLE_ISOLATED_WORLDS,
            HostCapability.AUTHENTICATED_MESSAGING,
            HostCapability.DOCUMENT_IDLE,
        )

    companion object {
        // Lab observations are not production feature flags.
        val production = HostCapabilities(emptyMap())
    }
}

internal sealed interface HostObservation {
    data class TabObserved(val tab: TabKey) : HostObservation // first seen, not created
    data class TabDestroyed(val tab: TabKey) : HostObservation
    data class WebContentsChanged(val previous: ContentsKey?, val current: ContentsKey) : HostObservation
    data class WebContentsDestroyed(val contents: ContentsKey) : HostObservation
    data class NavigationStarted(val contents: ContentsKey) : HostObservation // primary main frame only
    data class NavigationFinished(val contents: ContentsKey) : HostObservation // not necessarily committed
    data class PrimaryPageChanged(val contents: ContentsKey) : HostObservation // not document creation
    data class PrimaryDomLoaded(val contents: ContentsKey) : HostObservation // actual DOMContentLoaded, not registration timing
    data class FrameCreated(val frame: FrameKey) : HostObservation
    data class FrameDestroyed(val frame: FrameKey) : HostObservation
    data class RendererTerminated(val contents: ContentsKey) : HostObservation // primary main frame only
}
