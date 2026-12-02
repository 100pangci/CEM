package dev.cem.host.execution

import dev.cem.contract.DocumentKey
import dev.cem.contract.FrameKey
import dev.cem.contract.ProfileKey
import java.io.IOException

/**
 * Integration gate for the CDP execution backend.
 *
 * A grant is a naming device, not a proof of authentication. The caller must have independently
 * verified the Chrome package, signer, ABI, exact build, process identity and transport peer
 * before minting one. The only supported scenario is a disposable target created by this backend
 * in a browser context that this backend also created. There is intentionally no factory for
 * adopting a normal tab, an arbitrary target ID, or a privileged host target; no API in this
 * package accepts a target or document identifier from outside the backend.
 */
internal class CdpExecutionGrant private constructor(
    val verifiedProduct: String,
    val scenario: Scenario,
) {
    enum class Scenario {
        HOST_CREATED_DISPOSABLE_TARGET,
    }

    init {
        require(verifiedProduct.length in 1..128) { "verifiedProduct must be 1..128 chars" }
        require(verifiedProduct.none { it.isISOControl() }) {
            "verifiedProduct must not contain control characters"
        }
    }

    companion object {
        fun hostCreatedDisposableTargets(verifiedProduct: String): CdpExecutionGrant =
            CdpExecutionGrant(verifiedProduct, Scenario.HOST_CREATED_DISPOSABLE_TARGET)
    }

    override fun toString(): String = "CdpExecutionGrant(scenario=$scenario, product=$verifiedProduct)"
}

/** Typed failure raised by the CDP execution backend. The code never contains page-derived text. */
internal class CdpExecutionFailure(
    val code: CdpExecutionCode,
    cause: Throwable? = null,
) : IOException(code.name, cause)

internal enum class CdpExecutionCode {
    EXECUTION_CLOSED,
    AUTHORITY_UNKNOWN,
    TARGET_UNKNOWN,
    TARGET_LIMIT,
    WORLD_LIMIT,
    SCRIPT_LIMIT,
    SCRIPT_UNKNOWN,
    URL_UNSUPPORTED,
    WORLD_UNAVAILABLE,
    PAYLOAD_INVALID,
    BUILD_MISMATCH,
    COMMAND_TIMEOUT,
    COMMAND_FAILED,
    NAVIGATION_FAILED,
}

internal enum class CdpCloseReason {
    NAVIGATION,
    FRAME_DETACHED,
    CONTEXT_DESTROYED,
    CONTEXT_CLEARED,
    CONTEXT_REPLACED,
    WORLD_REMOVED,
    MESSAGE_LIMIT,
    TARGET_CLOSED,
    SESSION_DETACHED,
    RENDERER_CRASHED,
    PROTOCOL_VIOLATION,
    CONNECTION_LOST,
    BACKEND_CLOSED,
}

/**
 * Handle for one target that this backend created. The CDP target, browser context and session
 * identifiers stay private; callers cannot construct or repurpose this authority for another
 * target.
 */
internal class CdpTargetAuthority internal constructor(
    internal val ownership: Any,
    internal val handle: Long,
    val profile: ProfileKey,
) {
    override fun toString(): String = "CdpTargetAuthority($profile)"
}

/**
 * One committed main-frame document observed over the target's own CDP session.
 *
 * [observedUrl] is a browser observation for manifest matching only. It is never an identity key,
 * an authorization input, or evidence that a normal tab belongs to this target. [document] and
 * [frame] are backend-generated opaque keys, not CDP loader or frame identifiers.
 */
internal class CdpDocumentAuthority internal constructor(
    internal val ownership: Any,
    internal val handle: Long,
    val target: CdpTargetAuthority,
    val frame: FrameKey,
    val document: DocumentKey,
    val observedUrl: String,
) {
    val profile: ProfileKey get() = target.profile
    val isMainFrame: Boolean get() = true

    override fun toString(): String = "CdpDocumentAuthority($document)"
}

/**
 * A target-scoped isolated-world registration. It survives navigation; its scripts run in the
 * named world of every future document. [bindingName] and [receiverName] are generated JavaScript
 * identifiers used by the host bootstrap, not capability tokens.
 */
internal class CdpWorldRegistration internal constructor(
    internal val ownership: Any,
    internal val handle: Long,
    val target: CdpTargetAuthority,
    val worldName: String,
    val bindingName: String,
    val receiverName: String,
) {
    override fun toString(): String = "CdpWorldRegistration($worldName)"
}

/** One browser-attested isolated execution context for a committed document. */
internal class CdpWorldAuthority internal constructor(
    internal val ownership: Any,
    internal val handle: Long,
    val registration: CdpWorldRegistration,
    val document: CdpDocumentAuthority,
    internal val contextId: Int,
    internal val uniqueContextId: String,
) {
    override fun toString(): String = "CdpWorldAuthority(${document.document})"
}

/** Handle returned by [CdpExecutionBackend.addDocumentStartScript]. */
internal class CdpScriptHandle internal constructor(
    internal val ownership: Any,
    internal val handle: Long,
    val registration: CdpWorldRegistration,
) {
    override fun toString(): String = "CdpScriptHandle(<opaque>)"
}

/** Lifecycle events published by the backend. Listener callbacks must not block or send commands. */
internal sealed interface CdpExecutionEvent {
    data class TargetOpened(val target: CdpTargetAuthority) : CdpExecutionEvent

    data class DocumentOpened(val document: CdpDocumentAuthority) : CdpExecutionEvent

    data class DocumentClosed(
        val document: CdpDocumentAuthority,
        val reason: CdpCloseReason,
    ) : CdpExecutionEvent

    data class WorldOpened(val world: CdpWorldAuthority) : CdpExecutionEvent

    data class WorldClosed(
        val world: CdpWorldAuthority,
        val reason: CdpCloseReason,
    ) : CdpExecutionEvent

    data class BindingMessage(
        val world: CdpWorldAuthority,
        val payload: String,
    ) : CdpExecutionEvent

    data class TargetClosed(
        val target: CdpTargetAuthority,
        val reason: CdpCloseReason,
    ) : CdpExecutionEvent
}
