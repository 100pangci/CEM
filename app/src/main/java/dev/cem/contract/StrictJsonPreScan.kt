package dev.cem.contract

/** Generic structural error, with no dependency on a particular transport or API. */
enum class JsonScanError { MALFORMED, DUPLICATE_KEY, NESTING_TOO_DEEP }

sealed interface JsonScanResult {
    data object Ok : JsonScanResult
    data class Failed(val error: JsonScanError) : JsonScanResult
}

/**
 * Bounded pre-scan for parsers that must reject duplicate object keys before building a tree.
 * This is not a JSON parser; callers must still run their strict typed/tree parser afterwards.
 */
object StrictJsonPreScan {
    fun scan(text: String, maxDepth: Int): JsonScanResult {
        require(maxDepth > 0) { "maxDepth must be positive" }
        if (text.isEmpty()) return JsonScanResult.Failed(JsonScanError.MALFORMED)

        val stack = ArrayList<Container>()
        var depth = 0
        var index = 0
        while (index < text.length) {
            when (text[index]) {
                '{' -> {
                    depth += 1
                    if (depth > maxDepth) return JsonScanResult.Failed(JsonScanError.NESTING_TOO_DEEP)
                    markValueConsumed(stack)
                    stack.add(ObjectContainer(HashSet()))
                    index += 1
                }
                '[' -> {
                    depth += 1
                    if (depth > maxDepth) return JsonScanResult.Failed(JsonScanError.NESTING_TOO_DEEP)
                    markValueConsumed(stack)
                    stack.add(ArrayContainer)
                    index += 1
                }
                '}' -> {
                    if (stack.lastOrNull() !is ObjectContainer) return JsonScanResult.Failed(JsonScanError.MALFORMED)
                    stack.removeAt(stack.lastIndex)
                    depth -= 1
                    index += 1
                }
                ']' -> {
                    if (stack.lastOrNull() !is ArrayContainer) return JsonScanResult.Failed(JsonScanError.MALFORMED)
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
                    val decoded = readString(text, index) ?: return JsonScanResult.Failed(JsonScanError.MALFORMED)
                    val top = stack.lastOrNull()
                    if (top is ObjectContainer && top.expectingKey) {
                        if (!top.keys.add(decoded.value)) return JsonScanResult.Failed(JsonScanError.DUPLICATE_KEY)
                        top.expectingKey = false
                    }
                    index = decoded.nextIndex
                }
                ':', ' ', '\t', '\n', '\r' -> index += 1
                else -> {
                    val start = index
                    while (index < text.length && text[index] !in LITERAL_DELIMITERS) index++
                    if (index == start) return JsonScanResult.Failed(JsonScanError.MALFORMED)
                    val literal = text.substring(start, index)
                    if (literal !in LITERALS && !NUMBER.matches(literal)) {
                        return JsonScanResult.Failed(JsonScanError.MALFORMED)
                    }
                    markValueConsumed(stack)
                }
            }
        }
        return JsonScanResult.Ok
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
            when (val char = text[index]) {
                '"' -> return DecodedString(builder.toString(), index + 1)
                '\\' -> {
                    index += 1
                    if (index >= text.length) return null
                    when (text[index]) {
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
                else -> {
                    if (char.code < 0x20) return null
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
    private class ObjectContainer(val keys: MutableSet<String>) : Container { var expectingKey = true }
    private object ArrayContainer : Container
}
