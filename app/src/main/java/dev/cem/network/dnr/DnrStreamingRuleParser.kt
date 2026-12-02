package dev.cem.network.dnr

import java.io.BufferedReader
import java.io.IOException
import java.io.Reader

/**
 * Streaming parser for one static declarativeNetRequest ruleset.
 *
 * The parser consumes the top-level JSON array one rule object at a time, so the host never
 * materialises a complete JSON tree for a multi-megabyte ruleset. Each captured rule is then
 * validated by [DnrRuleParser], which keeps duplicate-key, unknown-field and type checks in one
 * place.
 *
 * Bounds applied while streaming:
 * - total characters consumed are capped by [DnrStaticLimits.maxRulesetBytes] (characters can
 *   never exceed UTF-8 bytes for this input);
 * - one captured rule is capped by [DnrStaticLimits.maxRuleChars];
 * - nesting is capped by [DnrLimits.maxJsonDepth];
 * - the rule count is capped by [DnrLimits.maxRulesPerRuleset].
 *
 * A non-array root, trailing content, unbalanced containers and duplicate rule IDs are rejected.
 */
internal object DnrStreamingRuleParser {
    fun parse(
        reader: Reader,
        key: RulesetKey,
        limits: DnrLimits = DnrLimits.DEFAULT,
        staticLimits: DnrStaticLimits = DnrStaticLimits.DEFAULT,
    ): DnrRulesetResult {
        // Reuse the shared key validation without duplicating its rules.
        when (val keyCheck = DnrRuleParser.parse("[]", key, limits)) {
            is DnrRulesetResult.Rejected -> return keyCheck
            is DnrRulesetResult.Accepted -> Unit
        }

        val input = Scanner(
            BufferedReader(reader, BUFFER_CHARS),
            maxChars = staticLimits.maxRulesetBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
        val rules = ArrayList<DnrRule>()
        val seenIds = HashSet<Int>()
        return try {
            val root = input.skipWhitespace()
            if (root != '['.code) {
                return rejected(
                    "$",
                    DnrIssueCode.WRONG_TYPE,
                    if (root < 0) "ruleset is empty" else "ruleset root must be a JSON array",
                )
            }
            input.readChar()

            var index = 0
            var afterOpen = true
            var afterComma = false
            while (true) {
                val next = input.skipWhitespace()
                if (next < 0) return malformed("unexpected end of ruleset JSON")
                if (next == ']'.code) {
                    if (afterComma) return malformed("trailing comma in ruleset array")
                    input.readChar()
                    break
                }
                if (!afterOpen && !afterComma) return malformed("expected ',' or ']' between rules")
                if (next != '{'.code) {
                    return rejected("$[$index]", DnrIssueCode.WRONG_TYPE, "rule must be a JSON object")
                }
                if (index >= limits.maxRulesPerRuleset) {
                    return rejected(
                        "$",
                        DnrIssueCode.LIMIT_EXCEEDED,
                        "ruleset exceeds ${limits.maxRulesPerRuleset} rules",
                    )
                }

                val captured = input.readRuleObject(index, limits.maxJsonDepth, staticLimits.maxRuleChars)
                val parsed = DnrRuleParser.parse("[$captured]", key, limits)
                val rule = when (parsed) {
                    is DnrRulesetResult.Rejected -> return DnrRulesetResult.Rejected(
                        parsed.issues.map { relocate(it, index) },
                    )
                    is DnrRulesetResult.Accepted -> parsed.ruleset.rules.singleOrNull()
                        ?: return malformed("rule parser returned an unexpected rule count")
                }
                if (!seenIds.add(rule.id)) {
                    return rejected(
                        "$[$index].id",
                        DnrIssueCode.DUPLICATE_RULE_ID,
                        "duplicate rule id ${rule.id}",
                    )
                }
                rules += rule
                index += 1
                afterOpen = false
                afterComma = false

                when (val separator = input.skipWhitespace()) {
                    ','.code -> {
                        input.readChar()
                        afterComma = true
                    }
                    ']'.code -> {
                        input.readChar()
                        break
                    }
                    -1 -> return malformed("unexpected end of ruleset JSON")
                    else -> return malformed("expected ',' or ']' after rule $index")
                }
            }

            if (input.skipWhitespace() >= 0) return malformed("trailing content after ruleset array")
            DnrRulesetResult.Accepted(ValidatedRuleset(key, rules))
        } catch (_: StreamLimitException) {
            rejected("$", DnrIssueCode.LIMIT_EXCEEDED, "ruleset exceeds its streaming size limit")
        } catch (exception: MalformedStream) {
            malformed(exception.message ?: "malformed ruleset JSON")
        } catch (_: IOException) {
            malformed("ruleset could not be read")
        }
    }

    private fun relocate(issue: DnrIssue, index: Int): DnrIssue {
        val path = when {
            issue.path == "$" -> "$[$index]"
            issue.path.startsWith("$[0]") -> "\$[$index]" + issue.path.removePrefix("$[0]")
            else -> issue.path
        }
        return issue.copy(path = path)
    }

    private fun malformed(message: String): DnrRulesetResult.Rejected =
        rejected("$", DnrIssueCode.INVALID_JSON, message)

    private fun rejected(path: String, code: DnrIssueCode, message: String): DnrRulesetResult.Rejected =
        DnrRulesetResult.Rejected(listOf(DnrIssue(path, code, message)))

    /** Bounded character source with one-character lookahead. */
    private class Scanner(
        private val reader: Reader,
        private val maxChars: Int,
    ) {
        private var lookahead = NO_LOOKAHEAD
        private var consumed = 0

        fun readChar(): Int {
            val value = if (lookahead != NO_LOOKAHEAD) {
                val pending = lookahead
                lookahead = NO_LOOKAHEAD
                pending
            } else {
                reader.read()
            }
            if (value >= 0) {
                consumed += 1
                if (consumed > maxChars) throw StreamLimitException()
            }
            return value
        }

        fun skipWhitespace(): Int {
            while (true) {
                val value = peek()
                if (value != ' '.code && value != '\t'.code && value != '\n'.code && value != '\r'.code) {
                    return value
                }
                readChar()
            }
        }

        private fun peek(): Int {
            if (lookahead == NO_LOOKAHEAD) {
                lookahead = reader.read()
                if (lookahead >= 0) {
                    consumed += 1
                    if (consumed > maxChars) throw StreamLimitException()
                }
            }
            return lookahead
        }

        /**
         * Captures one complete JSON object starting at the current `{`. The caller already
         * verified that the next character is `{`. Container types are tracked so a `}` cannot
         * close an array or vice versa.
         */
        fun readRuleObject(index: Int, maxDepth: Int, maxRuleChars: Int): String {
            val builder = StringBuilder(512)
            val stack = ArrayList<Char>(8)
            var inString = false
            var escaped = false

            val first = readChar()
            if (first < 0) throw MalformedStream("unexpected end of ruleset JSON")
            builder.append(first.toChar())
            stack.add('}')

            while (stack.isNotEmpty()) {
                val value = readChar()
                if (value < 0) throw MalformedStream("unexpected end of ruleset JSON in rule $index")
                val char = value.toChar()
                builder.append(char)
                if (builder.length > maxRuleChars) throw StreamLimitException()

                if (inString) {
                    when {
                        escaped -> escaped = false
                        char == '\\' -> escaped = true
                        char == '"' -> inString = false
                    }
                    continue
                }
                when (char) {
                    '"' -> inString = true
                    '{' -> {
                        if (stack.size >= maxDepth) throw StreamLimitException()
                        stack.add('}')
                    }
                    '[' -> {
                        if (stack.size >= maxDepth) throw StreamLimitException()
                        stack.add(']')
                    }
                    '}', ']' -> {
                        if (stack.last() != char) throw MalformedStream("unbalanced JSON container in rule $index")
                        stack.removeAt(stack.lastIndex)
                    }
                }
            }
            return builder.toString()
        }

        private companion object {
            const val NO_LOOKAHEAD = Int.MIN_VALUE
        }
    }

    private class StreamLimitException : RuntimeException()

    private class MalformedStream(message: String) : IOException(message)

    private const val BUFFER_CHARS = 16 * 1024
}
