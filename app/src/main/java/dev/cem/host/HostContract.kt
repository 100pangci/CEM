package dev.cem.host

import java.util.UUID

// Host-native observations are evidence inputs; they are not Runtime authority keys.
@JvmInline internal value class BrowserSessionKey(val value: UUID)
internal data class HostProfileKey(val browser: BrowserSessionKey, val partition: UUID, val offTheRecord: Boolean)
internal data class HostTabKey(val profile: HostProfileKey, val hostTabId: Int, val incarnation: UUID)
internal data class HostContentsKey(val tab: HostTabKey, val incarnation: UUID)
internal data class HostFrameHostId(val childId: Int, val routingId: Int)
internal data class HostFrameKey(val contents: HostContentsKey, val hostId: HostFrameHostId)

// Intentionally not constructed by the Java adapter. A Page or RFH correlation cannot serve as a
// document or execution authority, even if it looks unique in the observed navigation sequence.
internal data class HostDocumentKey(val frame: HostFrameKey, val hostDocumentToken: UUID)
internal data class HostExecutionContextKey(
    val document: HostDocumentKey,
    val connection: UUID,
    val uniqueContext: String,
)

internal typealias HostCapability = dev.cem.contract.HostCapability
internal typealias HostCapabilities = dev.cem.contract.CapabilityRegistry

internal sealed interface HostObservation {
    data class TabObserved(val tab: HostTabKey) : HostObservation // first seen, not created
    data class TabDestroyed(val tab: HostTabKey) : HostObservation
    data class WebContentsChanged(val previous: HostContentsKey?, val current: HostContentsKey) : HostObservation
    data class WebContentsDestroyed(val contents: HostContentsKey) : HostObservation
    data class NavigationStarted(val contents: HostContentsKey) : HostObservation // primary main frame only
    data class NavigationFinished(val contents: HostContentsKey) : HostObservation // not necessarily committed
    data class PrimaryPageChanged(val contents: HostContentsKey) : HostObservation // not document creation
    data class PrimaryDomLoaded(val contents: HostContentsKey) : HostObservation // actual DOMContentLoaded, not registration timing
    data class FrameCreated(val frame: HostFrameKey) : HostObservation
    data class FrameDestroyed(val frame: HostFrameKey) : HostObservation
    data class RendererTerminated(val contents: HostContentsKey) : HostObservation // primary main frame only
}
