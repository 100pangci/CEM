package dev.cem.network.dnr

import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * A URL matcher for a rule condition.
 *
 * [indexLiteral] is a lowercase literal that is guaranteed to occur in every URL this matcher
 * can accept. The rule store uses it to build a bounded sub-string index; `null` means the rule
 * has to be scanned for every request (for example, a regular expression).
 */
sealed interface DnrUrlMatcher {
    val indexLiteral: String?

    fun matches(url: String): Boolean
}

/** `condition` without `urlFilter`/`regexFilter`: every URL is accepted. */
object MatchAllUrlMatcher : DnrUrlMatcher {
    override val indexLiteral: String? = null

    override fun matches(url: String): Boolean = true
}

internal class DnrMatcherException(
    val code: DnrIssueCode,
    message: String,
) : IllegalArgumentException(message)

/**
 * Chrome-style `urlFilter`: `||` domain anchor, leading/trailing `|` URL anchors,
 * `*` wildcard and `^` separator.
 *
 * Matching is performed by a generated regular expression whose only metacharacters are the
 * fixed tokens below. User text is always passed through [Pattern.quote], so a urlFilter cannot
 * inject regex syntax or backtracking constructs.
 */
internal class LiteralUrlFilter internal constructor(
    val source: String,
    private val pattern: Pattern,
    private val caseSensitive: Boolean,
    private val domainAnchor: Boolean,
    override val indexLiteral: String?,
) : DnrUrlMatcher {
    override fun matches(url: String): Boolean {
        val target = if (caseSensitive) url else asciiLowercase(url)
        if (!domainAnchor) return pattern.matcher(target).find()

        val region = hostRegion(url) ?: return false
        var position = region.start
        while (position < region.endExclusive) {
            val atBoundary = position == region.start || url[position - 1] == '.'
            if (atBoundary) {
                val matcher = pattern.matcher(target)
                if (matcher.find(position) && matcher.start() == position) return true
            }
            val dot = url.indexOf('.', position)
            if (dot < 0 || dot + 1 >= region.endExclusive) break
            position = dot + 1
        }
        return false
    }

    private data class HostRegion(val start: Int, val endExclusive: Int)

    private fun hostRegion(url: String): HostRegion? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        val authorityStart = schemeEnd + 3
        var authorityEnd = url.length
        for (index in authorityStart until url.length) {
            val char = url[index]
            if (char == '/' || char == '?' || char == '#') {
                authorityEnd = index
                break
            }
        }
        if (authorityEnd <= authorityStart) return null

        val at = url.indexOf('@', authorityStart)
        val hostStart = if (at in authorityStart until authorityEnd) at + 1 else authorityStart
        if (hostStart >= authorityEnd) return null

        val hostEnd = if (url[hostStart] == '[') {
            val close = url.indexOf(']', hostStart)
            if (close !in hostStart until authorityEnd) return null
            close + 1
        } else {
            val colon = url.indexOf(':', hostStart)
            if (colon in hostStart until authorityEnd) colon else authorityEnd
        }
        if (hostEnd <= hostStart) return null
        return HostRegion(hostStart, hostEnd)
    }
}

/**
 * A validated ASCII RE2-style expression. Chrome performs a substring match, so this uses
 * [java.util.regex.Matcher.find].
 *
 * Every match runs against a [BudgetedCharSequence]. Catastrophic backtracking is stopped after
 * [maxCharAccesses] character reads and converted into [DnrEvaluationException]; the engine then
 * fails closed instead of returning an "allow" result.
 */
internal class RegexUrlFilter private constructor(
    private val pattern: Pattern,
    private val maxCharAccesses: Int,
) : DnrUrlMatcher {
    override val indexLiteral: String? = null

    override fun matches(url: String): Boolean {
        val counter = CharAccessCounter(maxCharAccesses)
        val input = BudgetedCharSequence(url, counter)
        return try {
            pattern.matcher(input).find()
        } catch (_: RegexBudgetExceeded) {
            throw DnrEvaluationException(
                "regexFilter exhausted its ${maxCharAccesses}-character evaluation budget",
            )
        }
    }

    private class CharAccessCounter(private var remaining: Int) {
        fun consume() {
            remaining -= 1
            if (remaining < 0) throw RegexBudgetExceeded()
        }
    }

    private class BudgetedCharSequence(
        private val delegate: CharSequence,
        private val counter: CharAccessCounter,
    ) : CharSequence {
        override val length: Int get() = delegate.length

        override fun get(index: Int): Char {
            counter.consume()
            return delegate[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            BudgetedCharSequence(delegate.subSequence(startIndex, endIndex), counter)

        override fun toString(): String = delegate.toString()
    }

    private class RegexBudgetExceeded : RuntimeException()

    companion object {
        fun compile(source: String, caseSensitive: Boolean, limits: DnrLimits): RegexUrlFilter {
            if (source.isEmpty()) {
                throw DnrMatcherException(DnrIssueCode.INVALID_REGEX_FILTER, "regexFilter must not be empty")
            }
            if (source.length > limits.maxRegexFilterChars) {
                throw DnrMatcherException(
                    DnrIssueCode.LIMIT_EXCEEDED,
                    "regexFilter is ${source.length} characters; limit is ${limits.maxRegexFilterChars}",
                )
            }
            if (source.any { it.code > 0x7F }) {
                throw DnrMatcherException(
                    DnrIssueCode.INVALID_REGEX_FILTER,
                    "regexFilter must be ASCII; encode non-ASCII input before matching",
                )
            }
            RegexComplexity.unsupportedReason(source)?.let {
                throw DnrMatcherException(DnrIssueCode.INVALID_REGEX_FILTER, it)
            }
            val flags = if (caseSensitive) 0 else Pattern.CASE_INSENSITIVE
            val pattern = try {
                Pattern.compile(source, flags)
            } catch (exception: PatternSyntaxException) {
                throw DnrMatcherException(
                    DnrIssueCode.INVALID_REGEX_FILTER,
                    "regexFilter is not a valid regular expression: ${exception.description}",
                )
            }
            return RegexUrlFilter(pattern, limits.maxRegexCharAccesses)
        }
    }
}

internal object DnrUrlMatcherFactory {
    fun urlFilter(source: String, caseSensitive: Boolean, limits: DnrLimits): DnrUrlMatcher {
        if (source.isEmpty()) {
            throw DnrMatcherException(DnrIssueCode.INVALID_URL_FILTER, "urlFilter must not be empty")
        }
        if (source.length > limits.maxUrlFilterChars) {
            throw DnrMatcherException(
                DnrIssueCode.LIMIT_EXCEEDED,
                "urlFilter is ${source.length} characters; limit is ${limits.maxUrlFilterChars}",
            )
        }
        if (source.any { it.isISOControl() }) {
            throw DnrMatcherException(
                DnrIssueCode.INVALID_URL_FILTER,
                "urlFilter must not contain control characters",
            )
        }

        var rest = source
        var domainAnchor = false
        var startAnchor = false
        var endAnchor = false

        if (rest.startsWith("||")) {
            domainAnchor = true
            rest = rest.substring(2)
            if (rest.isEmpty() || rest.first() == '*' || rest.first() == '^') {
                throw DnrMatcherException(
                    DnrIssueCode.INVALID_URL_FILTER,
                    "'||' must be followed by a literal domain prefix; '||*' is invalid",
                )
            }
        } else if (rest.startsWith("|")) {
            startAnchor = true
            rest = rest.substring(1)
        }

        if (rest.endsWith("|")) {
            endAnchor = true
            rest = rest.dropLast(1)
        }
        if (rest.isEmpty()) {
            throw DnrMatcherException(DnrIssueCode.INVALID_URL_FILTER, "urlFilter has no pattern body")
        }
        if ('|' in rest) {
            throw DnrMatcherException(
                DnrIssueCode.INVALID_URL_FILTER,
                "'|' is only supported as a leading or trailing URL anchor",
            )
        }

        val regex = StringBuilder()
        if (startAnchor && !domainAnchor) regex.append("\\A")
        val chunk = StringBuilder()
        val chunks = ArrayList<String>()

        fun flushChunk() {
            if (chunk.isEmpty()) return
            val literal = chunk.toString()
            chunks.add(literal)
            regex.append(Pattern.quote(literal))
            chunk.setLength(0)
        }

        for (char in rest) {
            when (char) {
                '*' -> {
                    flushChunk()
                    regex.append(".*")
                }
                '^' -> {
                    flushChunk()
                    regex.append("(?:[^A-Za-z0-9_.%\\-]|\\z)")
                }
                else -> chunk.append(if (caseSensitive) char else asciiLowercaseChar(char))
            }
        }
        flushChunk()
        if (endAnchor) regex.append("\\z")

        val pattern = try {
            Pattern.compile(regex.toString())
        } catch (exception: PatternSyntaxException) {
            throw DnrMatcherException(
                DnrIssueCode.INVALID_URL_FILTER,
                "urlFilter cannot be compiled: ${exception.description}",
            )
        }
        val indexLiteral = chunks.maxByOrNull { it.length }?.let(::asciiLowercase)
        return LiteralUrlFilter(
            source = source,
            pattern = pattern,
            caseSensitive = caseSensitive,
            domainAnchor = domainAnchor,
            indexLiteral = indexLiteral,
        )
    }

    fun regexFilter(source: String, caseSensitive: Boolean, limits: DnrLimits): DnrUrlMatcher =
        RegexUrlFilter.compile(source, caseSensitive, limits)
}

/** Conservative static checks for constructs Chrome's RE2 engine does not accept. */
internal object RegexComplexity {
    private const val MAX_GROUP_DEPTH = 64

    fun unsupportedReason(source: String): String? {
        var index = 0
        var escaped = false
        var inClass = false
        var groupDepth = 0
        while (index < source.length) {
            val char = source[index]
            if (escaped) {
                when {
                    char in '1'..'9' -> return "backreferences are not supported"
                    char == 'k' -> return "named backreferences are not supported"
                }
                escaped = false
                index += 1
                continue
            }
            if (char == '\\') {
                escaped = true
                index += 1
                continue
            }
            if (inClass) {
                if (char == ']') inClass = false
                index += 1
                continue
            }
            if (char == '[') {
                inClass = true
                index += 1
                continue
            }
            if (char == '(') {
                groupDepth += 1
                if (groupDepth > MAX_GROUP_DEPTH) return "regex group nesting exceeds $MAX_GROUP_DEPTH"
            } else if (char == ')') {
                if (groupDepth > 0) groupDepth -= 1
            }
            if (char == '(' && index + 1 < source.length && source[index + 1] == '?') {
                when {
                    source.startsWith("(?:", index) -> Unit
                    source.startsWith("(?P<", index) -> Unit
                    source.startsWith("(?=", index) ||
                        source.startsWith("(?!", index) ||
                        source.startsWith("(?<=", index) ||
                        source.startsWith("(?<!", index) ->
                        return "lookaround and lookbehind are not supported"
                    source.startsWith("(?<", index) ->
                        return "the (?<name>...) group syntax is not supported; use (?P<name>...)"
                    source.startsWith("(?#", index) -> return "regex comments are not supported"
                    // Inline flags such as (?i), (?im), (?i:...) and (?-i) are allowed.
                }
            }
            index += 1
        }

        if (hasNestedUnboundedQuantifier(source)) {
            return "nested unbounded quantifiers are not supported"
        }
        return null
    }

    private fun hasNestedUnboundedQuantifier(source: String): Boolean {
        val openGroups = ArrayList<Int>()
        var index = 0
        var escaped = false
        var inClass = false
        while (index < source.length) {
            val char = source[index]
            if (escaped) {
                escaped = false
                index += 1
                continue
            }
            if (char == '\\') {
                escaped = true
                index += 1
                continue
            }
            if (inClass) {
                if (char == ']') inClass = false
                index += 1
                continue
            }
            when (char) {
                '[' -> inClass = true
                '(' -> openGroups.add(index)
                ')' -> {
                    if (openGroups.isNotEmpty()) {
                        val open = openGroups.removeAt(openGroups.lastIndex)
                        if (isUnboundedQuantifierAt(source, index + 1)) {
                            val body = source.substring(open + 1, index)
                            if (containsUnboundedQuantifier(body)) return true
                        }
                    }
                }
            }
            index += 1
        }
        return false
    }

    private fun containsUnboundedQuantifier(source: String): Boolean {
        var index = 0
        var escaped = false
        var inClass = false
        while (index < source.length) {
            val char = source[index]
            if (escaped) {
                escaped = false
                index += 1
                continue
            }
            if (char == '\\') {
                escaped = true
                index += 1
                continue
            }
            if (inClass) {
                if (char == ']') inClass = false
                index += 1
                continue
            }
            when (char) {
                '[' -> inClass = true
                '*', '+' -> return true
                '{' -> {
                    if (isUnboundedQuantifierAt(source, index)) return true
                    val close = source.indexOf('}', index + 1)
                    if (close >= 0) index = close
                }
            }
            index += 1
        }
        return false
    }

    private fun isUnboundedQuantifierAt(source: String, index: Int): Boolean {
        if (index >= source.length) return false
        return when (source[index]) {
            '*', '+' -> true
            '{' -> {
                val close = source.indexOf('}', index + 1)
                if (close < 0) {
                    false
                } else {
                    source.substring(index + 1, close).endsWith(',')
                }
            }
            else -> false
        }
    }
}

/** Host/domain helpers shared by validation, indexing and matching. */
internal object DnrHosts {
    fun hostOfUrl(url: String): String? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        val authorityStart = schemeEnd + 3
        var authorityEnd = url.length
        for (index in authorityStart until url.length) {
            val char = url[index]
            if (char == '/' || char == '?' || char == '#') {
                authorityEnd = index
                break
            }
        }
        if (authorityEnd <= authorityStart) return null
        val at = url.indexOf('@', authorityStart)
        val hostStart = if (at in authorityStart until authorityEnd) at + 1 else authorityStart
        if (hostStart >= authorityEnd) return null
        val hostEnd = if (url[hostStart] == '[') {
            val close = url.indexOf(']', hostStart)
            if (close !in hostStart until authorityEnd) return null
            close + 1
        } else {
            val colon = url.indexOf(':', hostStart)
            if (colon in hostStart until authorityEnd) colon else authorityEnd
        }
        if (hostEnd <= hostStart) return null
        return normalizeHost(url.substring(hostStart, hostEnd))
    }

    fun normalizeHost(raw: String): String {
        var host = asciiLowercase(raw.trim())
        if (host.length >= 2 && host.first() == '[' && host.last() == ']') {
            host = host.substring(1, host.length - 1)
        }
        while (host.endsWith(".")) host = host.dropLast(1)
        return host
    }

    fun matchesDomain(host: String, domain: String): Boolean {
        val normalizedHost = normalizeHost(host)
        val normalizedDomain = normalizeHost(domain)
        if (normalizedHost.isEmpty() || normalizedDomain.isEmpty()) return false
        return normalizedHost == normalizedDomain || normalizedHost.endsWith(".$normalizedDomain")
    }

    fun matchesAny(host: String, domains: List<String>): Boolean = domains.any { matchesDomain(host, it) }

    /**
     * Validates and normalizes one domain-list entry. Returns null for anything that is not a
     * plain ASCII DNS name or IPv4 literal. Scheme, port, path, wildcard and IPv6 syntax are
     * rejected explicitly rather than silently reinterpreted.
     */
    fun validateDomain(value: String, limits: DnrLimits): String? {
        if (value.isEmpty() || value.length > limits.maxDomainChars) return null
        if (value.any { it.code > 0x7F || it.isWhitespace() || it.isISOControl() }) return null
        if (value.any { it in "/:?#@*[]%\\" }) return null
        if (value.startsWith('.') || value.endsWith('.')) return null
        val labels = value.split('.')
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return null
            if (label.first() == '-' || label.last() == '-') return null
            if (!label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }) return null
        }
        return asciiLowercase(value)
    }
}

internal fun asciiLowercase(text: String): String {
    val chars = CharArray(text.length)
    for (index in text.indices) {
        chars[index] = asciiLowercaseChar(text[index])
    }
    return String(chars)
}

internal fun asciiLowercaseChar(char: Char): Char =
    if (char in 'A'..'Z') (char.code + 32).toChar() else char
