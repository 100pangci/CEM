package dev.cem.bridge.rpc

/**
 * Identity types for the offline RPC authorization core.
 *
 * These objects are supplied by the host adapter from its own transport/context mapping.
 * They must never be populated from fields controlled by page JavaScript.
 */

private const val MAX_LEASE_TOKEN_CHARS = 128
private const val MAX_CONTEXT_ID_CHARS = 512

internal fun requireContextId(field: String, value: String, maxChars: Int = MAX_CONTEXT_ID_CHARS) {
    require(value.isNotEmpty()) { "$field must not be empty" }
    require(value.length <= maxChars) { "$field is too long" }
    require(value.none { it.isISOControl() }) { "$field must not contain control characters" }
}

/**
 * Opaque, host-provisioned lease token. Treat it as a bearer secret: never expose it to a page
 * and never put it in logs. [toString] is deliberately redacted.
 */
class LeaseId internal constructor(internal val token: String) {
    init {
        require(token.isNotEmpty()) { "lease token must not be empty" }
        require(token.length <= MAX_LEASE_TOKEN_CHARS) { "lease token is too long" }
        require(token.all { it.code in 0x21..0x7E }) { "lease token must be printable ASCII" }
    }

    override fun equals(other: Any?): Boolean = other is LeaseId && other.token == token

    override fun hashCode(): Int = token.hashCode()

    override fun toString(): String = "LeaseId(<opaque>)"
}

/** Host-authenticated browser/transport session. One live transport owns at most this context. */
data class TransportSessionId(val value: String) {
    init {
        requireContextId("transportSessionId", value)
    }

    override fun toString(): String = "TransportSessionId(<opaque>)"
}

/** Host-assigned frame instance. Not a value chosen by the renderer. */
data class FrameKey(val value: String) {
    init {
        requireContextId("frameKey", value)
    }

    override fun toString(): String = "FrameKey(<opaque>)"
}

/** Host-assigned document instance. A navigation must produce a new document key. */
data class DocumentKey(val value: String) {
    init {
        requireContextId("documentKey", value)
    }

    override fun toString(): String = "DocumentKey(<opaque>)"
}

/** Host-assigned profile, including incognito separation. */
data class ProfileKey(val value: String, val incognito: Boolean = false) {
    init {
        requireContextId("profileKey", value)
    }

    override fun toString(): String = "ProfileKey(incognito=$incognito)"
}

/** A concrete extension installation, not merely an extension id. */
data class ExtensionInstallation(
    val extensionId: String,
    val installationId: String,
) {
    init {
        requireContextId("extensionId", extensionId, maxChars = 128)
        requireContextId("installationId", installationId, maxChars = 256)
    }

    override fun toString(): String = "ExtensionInstallation(<opaque>)"
}

/** Full context to which one lease is bound. */
data class LeaseBinding(
    val session: TransportSessionId,
    val frame: FrameKey,
    val document: DocumentKey,
    val profile: ProfileKey,
    val installation: ExtensionInstallation,
) {
    override fun toString(): String =
        "LeaseBinding(session=<opaque>, frame=<opaque>, document=<opaque>, " +
            "profile=<opaque>, installation=<opaque>)"
}

/** Execution world as observed by the host adapter, never as claimed by the page. */
enum class World {
    ISOLATED,
    MAIN,
    UNKNOWN,
}

/**
 * Host-side ingress facts for one request.
 *
 * The constructor is internal to the module so that this object is not part of the page-facing
 * wire shape. In particular, the untrusted payload has no way to provide any of these fields.
 */
class HostIngress internal constructor(
    val leaseId: LeaseId,
    val world: World,
    val session: TransportSessionId,
    val frame: FrameKey,
    val document: DocumentKey,
    val profile: ProfileKey,
    val installation: ExtensionInstallation,
) {
    internal val binding: LeaseBinding =
        LeaseBinding(session, frame, document, profile, installation)

    override fun toString(): String = "HostIngress(world=$world, leaseId=$leaseId)"
}

/** Host-side record of a successfully provisioned lease. It contains no capabilities. */
class LeaseHandle internal constructor(
    val leaseId: LeaseId,
    val binding: LeaseBinding,
    val issuedAtMillis: Long,
    val expiresAtMillis: Long,
) {
    init {
        require(issuedAtMillis >= 0L) { "issuedAtMillis must be non-negative" }
        require(expiresAtMillis > issuedAtMillis) { "expiresAtMillis must be after issuedAtMillis" }
    }

    override fun toString(): String = "LeaseHandle(expiresAtMillis=$expiresAtMillis)"
}
