package dev.cem.bridge.rpc

import dev.cem.contract.JsonScanError
import dev.cem.contract.JsonScanResult
import dev.cem.contract.StrictJsonPreScan
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Coarse error returned across the (future) bridge. Deliberately does not reveal which context
 * check failed: an unknown lease, an expired lease, a cross-frame attempt and a stale generation
 * all collapse to [INVALID_CONTEXT]. The precise reason is host-side audit data only.
 */
enum class RpcError {
    INVALID_CONTEXT,
    MALFORMED_REQUEST,
    METHOD_NOT_ALLOWED,
    LIMIT_EXCEEDED,
    RATE_LIMITED,
    INTERNAL,
}

/** Precise host-side rejection reason. Never forward this to page JavaScript. */
enum class RpcRejectReason {
    TABLE_CLOSED,
    UNKNOWN_LEASE,
    EXPIRED_LEASE,
    CLOCK_INVALID,
    MAIN_WORLD,
    WORLD_NOT_ISOLATED,
    SESSION_MISMATCH,
    FRAME_MISMATCH,
    DOCUMENT_MISMATCH,
    PROFILE_MISMATCH,
    EXTENSION_MISMATCH,
    INSTALLATION_UNKNOWN,
    INSTALLATION_DISABLED,
    GENERATION_MISMATCH,
    RATE_LIMITED,
    MALFORMED_PAYLOAD,
    DUPLICATE_FIELD,
    NESTING_TOO_DEEP,
    UNKNOWN_FIELD,
    IDENTITY_FIELD,
    WRONG_TYPE,
    MISSING_FIELD,
    FIELD_TOO_LONG,
    TOO_MANY_FIELDS,
    REQUEST_TOO_LARGE,
    INVALID_TEXT,
    UNSUPPORTED_METHOD,
    INTERNAL_ERROR,
}

/**
 * The only command exposed by this offline core. It is a deterministic, side-effect-free echo.
 * There is intentionally no method table, handler injection, reflection, code evaluation, file
 * access, process access or network access.
 */
object RpcFixture {
    const val ECHO_METHOD: String = "fixture.echo"
}

/** Per-lease fixed-window budget. */
data class RpcRateLimit(
    val maxRequests: Int = 60,
    val windowMillis: Long = 1_000L,
) {
    init {
        require(maxRequests > 0) { "maxRequests must be positive" }
        require(windowMillis > 0L) { "windowMillis must be positive" }
    }
}

/**
 * Schema-level limits. [maxJsonChars] is checked before scanning/parsing, so a transport must pass
 * the raw JSON string and should enforce its own byte limit before allocating it.
 */
data class RpcLimits(
    val maxJsonChars: Int = 16_384,
    val maxJsonDepth: Int = 4,
    val maxRequestIdChars: Int = 128,
    val maxValueChars: Int = 2_048,
    val maxKeyChars: Int = 64,
    val maxTopLevelFields: Int = 8,
    val maxParamFields: Int = 4,
    val maxRequestChars: Int = 8_192,
    val rateLimit: RpcRateLimit = RpcRateLimit(),
) {
    init {
        require(maxJsonChars > 0) { "maxJsonChars must be positive" }
        require(maxJsonDepth >= 2) { "maxJsonDepth must allow a root object and its params object" }
        require(maxRequestIdChars > 0) { "maxRequestIdChars must be positive" }
        require(maxValueChars >= 0) { "maxValueChars must not be negative" }
        require(maxKeyChars > 0) { "maxKeyChars must be positive" }
        require(maxTopLevelFields >= 3) { "maxTopLevelFields must allow id, method and params" }
        require(maxParamFields >= 1) { "maxParamFields must allow the value field" }
        require(maxRequestChars > 0) { "maxRequestChars must be positive" }
    }
}

/**
 * Raw, untrusted JSON as decoded by the host transport. Do not pre-parse it with a parser that
 * silently keeps the last duplicate key; [RpcRequestCodec] performs its own strict pre-scan.
 */
class UntrustedJsPayload private constructor(internal val json: String) {
    companion object {
        fun fromJson(json: String): UntrustedJsPayload = UntrustedJsPayload(json)
    }

    override fun toString(): String = "UntrustedJsPayload(<untrusted>)"
}

sealed interface RpcDispatchResult {
    data class Echoed(val requestId: String, val value: String) : RpcDispatchResult
    data class Rejected(val error: RpcError) : RpcDispatchResult
}

/** Host-only audit event. It contains no payload text, profile data or lease token. */
data class RpcAuditEvent(val reason: RpcRejectReason)

fun interface RpcAuditSink {
    fun onRejected(event: RpcAuditEvent)

    companion object {
        val NONE: RpcAuditSink = RpcAuditSink { }
    }
}

private fun JsonScanError.rpcReason(): RpcRejectReason = when (this) {
    JsonScanError.DUPLICATE_KEY -> RpcRejectReason.DUPLICATE_FIELD
    JsonScanError.NESTING_TOO_DEEP -> RpcRejectReason.NESTING_TOO_DEEP
    JsonScanError.MALFORMED -> RpcRejectReason.MALFORMED_PAYLOAD
}

internal sealed interface RpcDecodeResult {
    data class Valid(val requestId: String, val value: String) : RpcDecodeResult
    data class Invalid(val reason: RpcRejectReason) : RpcDecodeResult
}

/**
 * Strict JSON codec for the single fixture command.
 *
 * Why the pre-scan exists: kotlinx.serialization's tree parser accepts duplicate object keys and
 * keeps the last value, and a deeply nested document can exhaust the parser stack. At a security
 * boundary both are unacceptable. [StrictJsonPreScan] therefore runs before the parser, rejects any
 * duplicate key after decoding JSON escapes, and enforces a shallow depth limit. The parser then
 * only sees an already-bounded, unambiguous document.
 */
internal object RpcRequestCodec {
    private val topLevelFields = setOf("id", "method", "params")
    private val paramFields = setOf("value")

    private val identityFields = setOf(
        "lease", "leaseid", "lease_id", "leasetoken", "token",
        "session", "sessionid", "session_id",
        "transportsession", "transportsessionid", "transportsession_id",
        "frame", "frameid", "frame_id", "framekey", "frame_key",
        "document", "documentid", "document_id", "documentkey", "document_key",
        "profile", "profileid", "profile_id", "profilekey", "profile_key", "incognito",
        "extension", "extensionid", "extension_id",
        "installation", "installationid", "installation_id", "installid", "install_id",
        "tab", "tabid", "tab_id", "target", "world", "generation", "origin", "principal",
    )

    private val forbiddenFields = setOf(
        "__proto__", "prototype", "constructor", "__definegetter__", "__definesetter__",
    )

    private val strictJson = Json {
        isLenient = false
        allowComments = false
        allowTrailingComma = false
        allowSpecialFloatingPointValues = false
    }

    fun decode(payload: UntrustedJsPayload, limits: RpcLimits): RpcDecodeResult {
        val json = payload.json
        if (json.length > limits.maxJsonChars) {
            return RpcDecodeResult.Invalid(RpcRejectReason.REQUEST_TOO_LARGE)
        }
        when (val scan = StrictJsonPreScan.scan(json, limits.maxJsonDepth)) {
            is JsonScanResult.Failed -> return RpcDecodeResult.Invalid(scan.error.rpcReason())
            JsonScanResult.Ok -> Unit
        }

        val rootElement = try {
            strictJson.parseToJsonElement(json)
        } catch (_: Exception) {
            return RpcDecodeResult.Invalid(RpcRejectReason.MALFORMED_PAYLOAD)
        }
        val root = rootElement as? JsonObject
            ?: return RpcDecodeResult.Invalid(RpcRejectReason.MALFORMED_PAYLOAD)
        if (root.size > limits.maxTopLevelFields) {
            return RpcDecodeResult.Invalid(RpcRejectReason.TOO_MANY_FIELDS)
        }

        val budget = CharBudget(limits.maxRequestChars)
        for ((key, element) in root) {
            classifyKey(key, topLevelFields, limits, budget)?.let {
                return RpcDecodeResult.Invalid(it)
            }
            val text = element.stringContentOrNull()
            if (text != null && !budget.add(text.length)) {
                return RpcDecodeResult.Invalid(RpcRejectReason.REQUEST_TOO_LARGE)
            }
        }
        if (!root.containsKey("id") || !root.containsKey("method") || !root.containsKey("params")) {
            return RpcDecodeResult.Invalid(RpcRejectReason.MISSING_FIELD)
        }

        val method = root["method"]?.stringContentOrNull()
            ?: return RpcDecodeResult.Invalid(RpcRejectReason.WRONG_TYPE)
        if (!isValidText(method)) {
            return RpcDecodeResult.Invalid(RpcRejectReason.INVALID_TEXT)
        }
        if (method != RpcFixture.ECHO_METHOD) {
            return RpcDecodeResult.Invalid(RpcRejectReason.UNSUPPORTED_METHOD)
        }

        val requestId = root["id"]?.stringContentOrNull()
            ?: return RpcDecodeResult.Invalid(RpcRejectReason.WRONG_TYPE)
        if (requestId.isEmpty() || !isSafeRequestId(requestId)) {
            return RpcDecodeResult.Invalid(RpcRejectReason.INVALID_TEXT)
        }
        if (requestId.length > limits.maxRequestIdChars) {
            return RpcDecodeResult.Invalid(RpcRejectReason.FIELD_TOO_LONG)
        }

        val params = root["params"] as? JsonObject
            ?: return RpcDecodeResult.Invalid(RpcRejectReason.WRONG_TYPE)
        if (params.size > limits.maxParamFields) {
            return RpcDecodeResult.Invalid(RpcRejectReason.TOO_MANY_FIELDS)
        }
        for ((key, element) in params) {
            classifyKey(key, paramFields, limits, budget)?.let {
                return RpcDecodeResult.Invalid(it)
            }
            val text = element.stringContentOrNull()
            if (text != null && !budget.add(text.length)) {
                return RpcDecodeResult.Invalid(RpcRejectReason.REQUEST_TOO_LARGE)
            }
        }
        if (!params.containsKey("value")) {
            return RpcDecodeResult.Invalid(RpcRejectReason.MISSING_FIELD)
        }

        val value = params["value"]?.stringContentOrNull()
            ?: return RpcDecodeResult.Invalid(RpcRejectReason.WRONG_TYPE)
        if (value.length > limits.maxValueChars) {
            return RpcDecodeResult.Invalid(RpcRejectReason.FIELD_TOO_LONG)
        }
        if (!isValidText(value)) {
            return RpcDecodeResult.Invalid(RpcRejectReason.INVALID_TEXT)
        }
        return RpcDecodeResult.Valid(requestId, value)
    }

    private fun classifyKey(
        key: String,
        allowed: Set<String>,
        limits: RpcLimits,
        budget: CharBudget,
    ): RpcRejectReason? {
        if (key.length > limits.maxKeyChars) return RpcRejectReason.FIELD_TOO_LONG
        if (!budget.add(key.length)) return RpcRejectReason.REQUEST_TOO_LARGE
        val lower = key.lowercase(Locale.ROOT)
        if (lower in forbiddenFields) return RpcRejectReason.MALFORMED_PAYLOAD
        if (lower in identityFields) return RpcRejectReason.IDENTITY_FIELD
        if (key !in allowed) return RpcRejectReason.UNKNOWN_FIELD
        return null
    }
}

private class CharBudget(private val maxChars: Int) {
    private var used: Long = 0L

    fun add(chars: Int): Boolean {
        used += chars.toLong()
        return used <= maxChars.toLong()
    }
}

private fun JsonElement.stringContentOrNull(): String? {
    val primitive = this as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

private fun isSafeRequestId(value: String): Boolean =
    value.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' ||
            it == '-' || it == '_' || it == '.' || it == ':'
    }

private fun isValidText(value: String): Boolean {
    var index = 0
    while (index < value.length) {
        val char = value[index]
        if (char.isHighSurrogate()) {
            if (index + 1 >= value.length || !value[index + 1].isLowSurrogate()) return false
            index += 2
            continue
        }
        if (char.isLowSurrogate()) return false
        if (char.isISOControl()) return false
        if (char.code == 0x2028 || char.code == 0x2029) return false
        index += 1
    }
    return true
}
