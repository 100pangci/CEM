package dev.cem.bridge.rpc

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

internal sealed interface RpcDecodeResult {
    data class Valid(val requestId: String, val value: String) : RpcDecodeResult
    data class Invalid(val reason: RpcRejectReason) : RpcDecodeResult
}

/**
 * Strict JSON codec for the single fixture command.
 *
 * Why the pre-scan exists: kotlinx.serialization's tree parser accepts duplicate object keys and
 * keeps the last value, and a deeply nested document can exhaust the parser stack. At a security
 * boundary both are unacceptable. [RpcJsonPreScan] therefore runs before the parser, rejects any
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
        when (val scan = RpcJsonPreScan.scan(json, limits.maxJsonDepth)) {
            is RpcJsonPreScanResult.Failed ->
                return RpcDecodeResult.Invalid(scan.reason)
            RpcJsonPreScanResult.Ok -> Unit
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

internal sealed interface RpcJsonPreScanResult {
    object Ok : RpcJsonPreScanResult
    data class Failed(val reason: RpcRejectReason) : RpcJsonPreScanResult
}

/**
 * A shallow, duplicate-aware pre-scan. It is not a replacement for the JSON parser; it only
 * enforces the two properties the tree parser cannot enforce safely:
 * - every object has unique keys, after decoding `\uXXXX` escapes, and
 * - nesting depth stays below the configured limit before recursive parsing starts,
 * - unquoted literals have JSON grammar, including when targeting a JsonElement rather than a type.
 *
 * Strings are skipped as units so braces and commas inside them do not affect either check.
 */
internal object RpcJsonPreScan {
    fun scan(text: String, maxDepth: Int): RpcJsonPreScanResult {
        if (text.isEmpty()) return RpcJsonPreScanResult.Failed(RpcRejectReason.MALFORMED_PAYLOAD)

        val stack = ArrayList<Container>()
        var depth = 0
        var index = 0
        while (index < text.length) {
            when (text[index]) {
                '{' -> {
                    depth += 1
                    if (depth > maxDepth) {
                        return RpcJsonPreScanResult.Failed(RpcRejectReason.NESTING_TOO_DEEP)
                    }
                    markValueConsumed(stack)
                    stack.add(ObjectContainer(HashSet()))
                    index += 1
                }
                '[' -> {
                    depth += 1
                    if (depth > maxDepth) {
                        return RpcJsonPreScanResult.Failed(RpcRejectReason.NESTING_TOO_DEEP)
                    }
                    markValueConsumed(stack)
                    stack.add(ArrayContainer)
                    index += 1
                }
                '}' -> {
                    if (stack.lastOrNull() !is ObjectContainer) {
                        return RpcJsonPreScanResult.Failed(RpcRejectReason.MALFORMED_PAYLOAD)
                    }
                    stack.removeAt(stack.lastIndex)
                    depth -= 1
                    index += 1
                }
                ']' -> {
                    if (stack.lastOrNull() !is ArrayContainer) {
                        return RpcJsonPreScanResult.Failed(RpcRejectReason.MALFORMED_PAYLOAD)
                    }
                    stack.removeAt(stack.lastIndex)
                    depth -= 1
                    index += 1
                }
                ',' -> {
                    val top = stack.lastOrNull()
                    if (top is ObjectContainer) top.expectingKey = true
                    index += 1
                }
                '"' -> {
                    val decoded = readString(text, index)
                        ?: return RpcJsonPreScanResult.Failed(RpcRejectReason.MALFORMED_PAYLOAD)
                    val top = stack.lastOrNull()
                    if (top is ObjectContainer && top.expectingKey) {
                        if (!top.keys.add(decoded.value)) {
                            return RpcJsonPreScanResult.Failed(RpcRejectReason.DUPLICATE_FIELD)
                        }
                        top.expectingKey = false
                    }
                    index = decoded.nextIndex
                }
                ':', ' ', '\t', '\n', '\r' -> index += 1
                else -> {
                    val start = index
                    while (index < text.length && text[index] !in LITERAL_DELIMITERS) index++
                    if (index == start) return RpcJsonPreScanResult.Failed(RpcRejectReason.MALFORMED_PAYLOAD)
                    val literal = text.substring(start, index)
                    if (literal !in LITERALS && !NUMBER.matches(literal)) {
                        return RpcJsonPreScanResult.Failed(RpcRejectReason.MALFORMED_PAYLOAD)
                    }
                    markValueConsumed(stack)
                }
            }
        }
        return RpcJsonPreScanResult.Ok
    }

    private const val LITERAL_DELIMITERS = "[]{}:,\" \t\n\r"
    private val LITERALS = setOf("null", "true", "false")
    private val NUMBER = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")

    private fun markValueConsumed(stack: List<Container>) {
        val top = stack.lastOrNull()
        if (top is ObjectContainer) top.expectingKey = false
    }

    private fun readString(text: String, start: Int): DecodedString? {
        val builder = StringBuilder()
        var index = start + 1
        while (index < text.length) {
            val char = text[index]
            when {
                char == '"' -> return DecodedString(builder.toString(), index + 1)
                char == '\\' -> {
                    index += 1
                    if (index >= text.length) return null
                    when (val escaped = text[index]) {
                        '"' -> builder.append('"')
                        '\\' -> builder.append('\\')
                        '/' -> builder.append('/')
                        'b' -> builder.append('\b')
                        'f' -> builder.append('\u000C')
                        'n' -> builder.append('\n')
                        'r' -> builder.append('\r')
                        't' -> builder.append('\t')
                        'u' -> {
                            if (index + 4 >= text.length) return null
                            var codePoint = 0
                            for (offset in 1..4) {
                                val digit = hexValue(text[index + offset]) ?: return null
                                codePoint = (codePoint shl 4) or digit
                            }
                            builder.append(codePoint.toChar())
                            index += 4
                        }
                        else -> return null
                    }
                    index += 1
                }
                char.code < 0x20 -> return null
                else -> {
                    builder.append(char)
                    index += 1
                }
            }
        }
        return null
    }

    private fun hexValue(char: Char): Int? = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> null
    }

    private class DecodedString(val value: String, val nextIndex: Int)

    private sealed interface Container

    private class ObjectContainer(val keys: MutableSet<String>) : Container {
        var expectingKey: Boolean = true
    }

    private object ArrayContainer : Container
}
