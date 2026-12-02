package dev.cem.contract

import java.util.UUID

private const val MAX_LEASE_TOKEN_CHARS = 128
private const val MAX_CONTEXT_ID_CHARS = 512

internal fun requireContextId(field: String, value: String, maxChars: Int = MAX_CONTEXT_ID_CHARS) {
    require(value.isNotEmpty()) { "$field must not be empty" }
    require(value.length <= maxChars) { "$field is too long" }
    require(value.none { it.isISOControl() }) { "$field must not contain control characters" }
}

/** Host-authenticated browser connection. It is never accepted from extension payloads. */
data class TransportSessionId(val value: String) {
    init { requireContextId("transportSessionId", value) }
    override fun toString(): String = "TransportSessionId(<opaque>)"
}

/** Host-assigned profile partition identity. Incognito state is explicit and never inferred. */
data class ProfileKey(val value: String, val incognito: Boolean = false) {
    init { requireContextId("profileKey", value) }
    override fun toString(): String = "ProfileKey(incognito=$incognito)"
}

/** Host-assigned frame instance, not a renderer supplied number. */
data class FrameKey(val value: String) {
    init { requireContextId("frameKey", value) }
    override fun toString(): String = "FrameKey(<opaque>)"
}

/** Host-assigned document instance. A new committed document requires a new key. */
data class DocumentKey(val value: String) {
    init { requireContextId("documentKey", value) }
    override fun toString(): String = "DocumentKey(<opaque>)"
}

/** One committed installation, distinct from an extension ID alone. */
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

/** Generation-bound identity used to revoke stale execution after install, grant or enable changes. */
data class InstallationRef(
    val installation: ExtensionInstallation,
    val generation: Long,
) {
    init { require(generation >= 0L) { "generation must be non-negative" } }
}

/** Trusted context tuple shared by Runtime and bridge adapters. */
data class ExecutionScope(
    val session: TransportSessionId,
    val profile: ProfileKey,
    val frame: FrameKey,
    val document: DocumentKey,
    val installation: InstallationRef,
)

/** Execution world as observed by a trusted host adapter, never claimed by page script. */
enum class World {
    ISOLATED,
    MAIN,
    UNKNOWN,
}

/** Host-assigned identity of one JS execution context. */
data class ExecutionContextKey(
    val document: DocumentKey,
    val connection: UUID,
    val uniqueContext: String,
) {
    init { requireContextId("uniqueContext", uniqueContext) }
    override fun toString(): String = "ExecutionContextKey(<opaque>)"
}

/** Opaque lease token. It is a bearer secret and must never appear in logs. */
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

/** Complete immutable authority binding for one installed extension in one document. */
data class LeaseBinding(
    val session: TransportSessionId,
    val frame: FrameKey,
    val document: DocumentKey,
    val profile: ProfileKey,
    val installation: ExtensionInstallation,
) {
    override fun toString(): String =
        "LeaseBinding(session=<opaque>, frame=<opaque>, document=<opaque>, profile=<opaque>, installation=<opaque>)"
}

/** Host-side facts reconstructed after authenticating the transport, never from wire JSON. */
class HostIngress internal constructor(
    val leaseId: LeaseId,
    val world: World,
    val session: TransportSessionId,
    val frame: FrameKey,
    val document: DocumentKey,
    val profile: ProfileKey,
    val installation: ExtensionInstallation,
) {
    internal val binding = LeaseBinding(session, frame, document, profile, installation)
    override fun toString(): String = "HostIngress(world=$world, leaseId=$leaseId)"
}

/** Host-side record of a successfully provisioned lease. */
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
