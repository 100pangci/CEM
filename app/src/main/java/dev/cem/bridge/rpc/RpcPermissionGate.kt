package dev.cem.bridge.rpc

/**
 * Offline authorization gate for the future bridge.
 *
 * This is deliberately not a transport and not a JavaScript binding. The host adapter must:
 * 1. authenticate a browser/transport session and map the real frame, document, profile and
 *    extension installation itself;
 * 2. provision a lease through [HostContextTable.provision] and associate its opaque id with that
 *    live context;
 * 3. pass the raw JSON payload plus a [HostIngress] built from its own mapping.
 *
 * Page JavaScript cannot provide any identity field. Only [RpcFixture.ECHO_METHOD] is executable,
 * and its implementation is a fixed, side-effect-free echo. There is no method table, handler
 * injection, reflection, dynamic code execution, file/process access or network access.
 *
 * Rejections returned to the caller use coarse [RpcError] values. Detailed reasons are emitted
 * only to the host-controlled [RpcAuditSink].
 */
class RpcPermissionGate(
    private val contexts: HostContextTable,
    private val limits: RpcLimits = RpcLimits(),
    private val audit: RpcAuditSink = RpcAuditSink.NONE,
) {
    fun dispatch(ingress: HostIngress, payload: UntrustedJsPayload): RpcDispatchResult {
        val evaluation = contexts.withLock {
            val denial = checkLocked(ingress, charge = true)
            if (denial == null) decodeEcho(payload) else rejected(errorFor(denial), denial)
        }
        evaluation.auditReason?.let(::reportDenial)
        return evaluation.result
    }

    /** Internal, typed authorization for a fixed runtime handler. Check and effect share the lock. */
    internal fun <T : Any> withAuthorized(
        ingress: HostIngress,
        onRejected: (RpcError) -> T,
        operation: (LeaseBinding) -> T,
    ): T {
        val (result, denial) = contexts.withLock {
            val reason = checkLocked(ingress, charge = true)
            if (reason == null) operation(ingress.binding) to null else null to reason
        }
        if (result != null) return result
        return onRejected(errorFor(checkNotNull(denial))).also { reportDenial(denial) }
    }

    internal fun canDeliver(ingress: HostIngress): Boolean =
        contexts.withLock { checkLocked(ingress, charge = false) == null }

    private fun checkLocked(ingress: HostIngress, charge: Boolean): RpcRejectReason? {
        val now = contexts.nowLocked()
        return when (val authorization = contexts.authorizeLocked(ingress, now)) {
            is ContextAuthorization.Rejected -> authorization.reason
            is ContextAuthorization.Authorized -> if (charge &&
                !contexts.consumeRateLocked(authorization.record, now, limits.rateLimit)
            ) RpcRejectReason.RATE_LIMITED else null
        }
    }

    private fun reportDenial(reason: RpcRejectReason) {
        try {
            audit.onRejected(RpcAuditEvent(reason))
        } catch (_: Exception) {
            // An audit sink failure must not turn a rejection into a page-visible crash.
        }
    }

    private fun decodeEcho(payload: UntrustedJsPayload): Evaluation {
        val decoded = try {
            RpcRequestCodec.decode(payload, limits)
        } catch (_: Exception) {
            return rejected(RpcError.MALFORMED_REQUEST, RpcRejectReason.MALFORMED_PAYLOAD)
        }
        return when (decoded) {
            is RpcDecodeResult.Invalid -> {
                val reason = decoded.reason
                rejected(errorFor(reason), reason)
            }
            is RpcDecodeResult.Valid -> {
                // The only executable behavior. No dispatch table, reflection or evaluation.
                Evaluation(
                    result = RpcDispatchResult.Echoed(decoded.requestId, decoded.value),
                    auditReason = null,
                )
            }
        }
    }

    private fun rejected(error: RpcError, reason: RpcRejectReason): Evaluation =
        Evaluation(RpcDispatchResult.Rejected(error), reason)

    private fun errorFor(reason: RpcRejectReason): RpcError = when (reason) {
        RpcRejectReason.TABLE_CLOSED,
        RpcRejectReason.UNKNOWN_LEASE,
        RpcRejectReason.EXPIRED_LEASE,
        RpcRejectReason.MAIN_WORLD,
        RpcRejectReason.WORLD_NOT_ISOLATED,
        RpcRejectReason.SESSION_MISMATCH,
        RpcRejectReason.FRAME_MISMATCH,
        RpcRejectReason.DOCUMENT_MISMATCH,
        RpcRejectReason.PROFILE_MISMATCH,
        RpcRejectReason.EXTENSION_MISMATCH,
        RpcRejectReason.INSTALLATION_UNKNOWN,
        RpcRejectReason.INSTALLATION_DISABLED,
        RpcRejectReason.GENERATION_MISMATCH,
        -> RpcError.INVALID_CONTEXT

        RpcRejectReason.CLOCK_INVALID,
        RpcRejectReason.INTERNAL_ERROR,
        -> RpcError.INTERNAL

        RpcRejectReason.RATE_LIMITED -> RpcError.RATE_LIMITED

        RpcRejectReason.NESTING_TOO_DEEP,
        RpcRejectReason.FIELD_TOO_LONG,
        RpcRejectReason.TOO_MANY_FIELDS,
        RpcRejectReason.REQUEST_TOO_LARGE,
        -> RpcError.LIMIT_EXCEEDED

        RpcRejectReason.UNSUPPORTED_METHOD -> RpcError.METHOD_NOT_ALLOWED

        RpcRejectReason.MALFORMED_PAYLOAD,
        RpcRejectReason.DUPLICATE_FIELD,
        RpcRejectReason.UNKNOWN_FIELD,
        RpcRejectReason.IDENTITY_FIELD,
        RpcRejectReason.WRONG_TYPE,
        RpcRejectReason.MISSING_FIELD,
        RpcRejectReason.INVALID_TEXT,
        -> RpcError.MALFORMED_REQUEST
    }

    private data class Evaluation(
        val result: RpcDispatchResult,
        val auditReason: RpcRejectReason?,
    )
}
