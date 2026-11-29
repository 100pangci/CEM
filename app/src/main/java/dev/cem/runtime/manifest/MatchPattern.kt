package dev.cem.runtime.manifest

import java.net.URI

enum class MatchPatternErrorCode {
    EMPTY,
    TOO_LONG,
    WHITESPACE,
    MALFORMED,
    UNSUPPORTED_PATTERN,
    UNSUPPORTED_SCHEME,
    INVALID_HOST,
    INVALID_PATH,
}

class InvalidMatchPatternException(
    val code: MatchPatternErrorCode,
    message: String,
) : IllegalArgumentException(message)

/**
 * A deliberately small Chrome-compatible match pattern.
 *
 * Supported syntax:
 * - schemes: `http`, `https`, `*` (which means http and https only)
 * - host: `*`, `*.example.com`, or a literal DNS/IPv4/IPv6 host
 * - path: a leading `/` plus `*` wildcards; query and fragment syntax is rejected
 *
 * Ports are not part of a match pattern and are ignored when matching, matching
 * Chrome's behavior. The path is matched against the URL path only; query and
 * fragment are ignored.
 *
 * Unsupported Chrome syntax such as `<all_urls>`, `file`, `ftp`, `urn`, `ws`
 * and `wss` is rejected explicitly instead of being interpreted loosely.
 */
class MatchPattern private constructor(
    val source: String,
    private val schemes: Set<String>,
    private val hostRule: HostRule,
    private val pathPattern: PathPattern,
) {
    fun matches(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return false
        }

        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme !in schemes) return false

        val rawHost = uri.host ?: return false
        if (!matchesHost(rawHost)) return false

        val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        return pathPattern.matches(path)
    }

    /** Compare ordered literal chunks, without regex backtracking on attacker-controlled URLs. */
    private class PathPattern(private val chunks: List<String>) {
        fun matches(path: String): Boolean {
            if (chunks.size == 1) return path == chunks[0]
            val prefix = chunks.first()
            val suffix = chunks.last()
            val end = path.length - suffix.length
            if (end < prefix.length || !path.startsWith(prefix) || !path.endsWith(suffix)) return false
            var cursor = prefix.length
            for (index in 1 until chunks.lastIndex) {
                val chunk = chunks[index]
                if (chunk.isEmpty()) continue
                val position = path.indexOf(chunk, cursor)
                if (position < 0 || position + chunk.length > end) return false
                cursor = position + chunk.length
            }
            return true
        }
    }

    private fun matchesHost(rawHost: String): Boolean {
        val host = normalizeHost(rawHost)
        if (host.isEmpty()) return false
        return when (val rule = hostRule) {
            HostRule.Any -> true
            is HostRule.Exact -> host == rule.host
            is HostRule.Subdomains -> host == rule.base || host.endsWith(".${rule.base}")
        }
    }

    private sealed interface HostRule {
        object Any : HostRule
        data class Exact(val host: String) : HostRule
        data class Subdomains(val base: String) : HostRule
    }

    companion object {
        const val DEFAULT_MAX_CHARS: Int = 2_048

        fun parse(source: String, maxChars: Int = DEFAULT_MAX_CHARS): MatchPattern {
            require(maxChars > 0) { "maxChars must be positive" }
            if (source.isEmpty()) {
                fail(MatchPatternErrorCode.EMPTY, "match pattern is empty")
            }
            if (source.length > maxChars) {
                fail(
                    MatchPatternErrorCode.TOO_LONG,
                    "match pattern is ${source.length} characters; limit is $maxChars",
                )
            }
            if (source.any { it.isWhitespace() || it.isISOControl() }) {
                fail(MatchPatternErrorCode.WHITESPACE, "match pattern must not contain whitespace or control characters")
            }
            if (source == "<all_urls>") {
                fail(
                    MatchPatternErrorCode.UNSUPPORTED_PATTERN,
                    "<all_urls> is not supported; list explicit http/https patterns",
                )
            }

            val schemeEnd = source.indexOf("://")
            if (schemeEnd <= 0) {
                fail(MatchPatternErrorCode.MALFORMED, "match pattern must start with <scheme>://")
            }

            val schemeText = source.substring(0, schemeEnd)
            val schemes = when (schemeText.lowercase()) {
                "http" -> setOf("http")
                "https" -> setOf("https")
                "*" -> setOf("http", "https")
                else -> fail(
                    MatchPatternErrorCode.UNSUPPORTED_SCHEME,
                    "scheme '$schemeText' is not supported; use http, https or *",
                )
            }

            val afterScheme = source.substring(schemeEnd + 3)
            val pathStart = afterScheme.indexOf('/')
            if (pathStart <= 0) {
                fail(
                    MatchPatternErrorCode.MALFORMED,
                    "match pattern must contain a non-empty host and a path starting with '/'",
                )
            }

            val hostRule = parseHost(afterScheme.substring(0, pathStart))
            val pathRegex = compilePath(afterScheme.substring(pathStart))

            return MatchPattern(source, schemes, hostRule, pathRegex)
        }

        fun parseOrNull(source: String, maxChars: Int = DEFAULT_MAX_CHARS): MatchPattern? =
            try {
                parse(source, maxChars)
            } catch (_: InvalidMatchPatternException) {
                null
            }

        private fun parseHost(text: String): HostRule {
            if (text.isEmpty()) {
                fail(MatchPatternErrorCode.INVALID_HOST, "host is empty")
            }
            if (text == "*") return HostRule.Any
            if (text.startsWith("*.")) {
                val base = text.substring(2)
                if (base.isEmpty()) {
                    fail(MatchPatternErrorCode.INVALID_HOST, "'*.' must be followed by a host name")
                }
                if ('*' in base) {
                    fail(MatchPatternErrorCode.INVALID_HOST, "'*' is only allowed as the whole host or as a '*.' prefix")
                }
                validateHostLiteral(base)
                return HostRule.Subdomains(base.lowercase())
            }
            if ('*' in text) {
                fail(MatchPatternErrorCode.INVALID_HOST, "'*' is only allowed as the whole host or as a '*.' prefix")
            }
            validateHostLiteral(text)
            return HostRule.Exact(normalizeHost(text))
        }

        private fun validateHostLiteral(text: String) {
            if (text.startsWith("[") || text.endsWith("]")) {
                if (!text.startsWith("[") || !text.endsWith("]") || text.length <= 2) {
                    fail(MatchPatternErrorCode.INVALID_HOST, "invalid IPv6 host")
                }
                val inner = text.substring(1, text.length - 1)
                val valid = inner.isNotEmpty() && inner.all {
                    it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.'
                }
                if (!valid) {
                    fail(MatchPatternErrorCode.INVALID_HOST, "invalid IPv6 host")
                }
                return
            }

            if (text.length > 253) {
                fail(MatchPatternErrorCode.INVALID_HOST, "host is longer than 253 characters")
            }
            val labels = text.split('.')
            if (labels.any { it.isEmpty() }) {
                fail(MatchPatternErrorCode.INVALID_HOST, "host must not contain empty labels")
            }
            for (label in labels) {
                if (label.length > 63) {
                    fail(MatchPatternErrorCode.INVALID_HOST, "host label is longer than 63 characters")
                }
                if (!label.all { isAsciiAlphaNumeric(it) || it == '-' }) {
                    fail(MatchPatternErrorCode.INVALID_HOST, "host contains unsupported characters")
                }
                if (label.first() == '-' || label.last() == '-') {
                    fail(MatchPatternErrorCode.INVALID_HOST, "host labels must not start or end with '-'")
                }
            }
        }

        private fun compilePath(path: String): PathPattern {
            if (!path.startsWith("/")) {
                fail(MatchPatternErrorCode.INVALID_PATH, "path must start with '/'")
            }
            if (path.contains('\\')) {
                fail(MatchPatternErrorCode.INVALID_PATH, "path must use '/' separators")
            }
            if (path.contains('?') || path.contains('#')) {
                fail(MatchPatternErrorCode.INVALID_PATH, "match patterns cannot contain query or fragment syntax")
            }
            return PathPattern(path.split('*'))
        }

        private fun isAsciiAlphaNumeric(character: Char): Boolean =
            character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9'

        private fun normalizeHost(raw: String): String {
            val lower = raw.lowercase()
            return if (lower.length >= 2 && lower.first() == '[' && lower.last() == ']') {
                lower.substring(1, lower.length - 1)
            } else {
                lower
            }
        }

        private fun fail(code: MatchPatternErrorCode, message: String): Nothing =
            throw InvalidMatchPatternException(code, message)
    }
}
