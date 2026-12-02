package dev.cem.runtime.locale

import dev.cem.contract.JsonScanResult
import dev.cem.contract.StrictJsonPreScan
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One catalog entry after validation. Placeholder names are lowercased ASCII. */
internal data class LocalizedMessage(
    val message: String,
    val placeholders: Map<String, String> = emptyMap(),
)

/**
 * A strict, bounded view over one `_locales/<locale>/messages.json` file.
 *
 * Invalid individual entries are skipped rather than making every message unavailable; Chrome
 * rejects such a package at load time, while CEM must not let optional presentation data break a
 * previously installed extension. A malformed catalog as a whole (bad JSON, invalid UTF-8, wrong
 * root type, oversized) is reported as null.
 */
internal class MessageCatalog private constructor(
    private val messages: Map<String, LocalizedMessage>,
) {
    val size: Int get() = messages.size

    fun find(name: String): LocalizedMessage? = messages[name.lowercase(Locale.ROOT)]

    /** Snapshot for hosts that need to implement synchronous `getMessage` locally. */
    fun all(): Map<String, LocalizedMessage> = messages

    companion object {
        const val MAX_BYTES: Long = 512L * 1024
        const val MAX_MESSAGE_CHARS: Int = 65_536
        const val MAX_PLACEHOLDER_CONTENT_CHARS: Int = 4_096
        private const val MAX_DEPTH = 16
        private val NAME = Regex("[a-zA-Z0-9_@]+")
        private val STRICT_JSON = Json {
            isLenient = false
            allowTrailingComma = false
            allowComments = false
            allowSpecialFloatingPointValues = false
        }

        fun parse(bytes: ByteArray, maxBytes: Long = MAX_BYTES): MessageCatalog? {
            if (bytes.isEmpty() || bytes.size.toLong() > maxBytes) return null
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
                    .removePrefix(0xFEFF.toChar().toString())
            } catch (_: CharacterCodingException) {
                return null
            }
            if (StrictJsonPreScan.scan(text, MAX_DEPTH) != JsonScanResult.Ok) return null
            val root = try {
                STRICT_JSON.parseToJsonElement(text) as? JsonObject
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } ?: return null

            val messages = LinkedHashMap<String, LocalizedMessage>()
            for ((rawName, rawValue) in root) {
                if (!NAME.matches(rawName)) continue
                val entry = rawValue as? JsonObject ?: continue
                val message = entry.string("message") ?: continue
                if (message.length > MAX_MESSAGE_CHARS) continue
                val placeholders = parsePlaceholders(entry["placeholders"]) ?: continue
                // Chrome treats message names case-insensitively; later duplicates win, matching
                // the behavior of its JSON dictionary loader.
                messages[rawName.lowercase(Locale.ROOT)] = LocalizedMessage(message, placeholders)
            }
            return MessageCatalog(messages)
        }

        private fun parsePlaceholders(element: JsonElement?): Map<String, String>? {
            if (element == null) return emptyMap()
            val objectValue = element as? JsonObject ?: return null
            val placeholders = HashMap<String, String>()
            for ((rawName, rawEntry) in objectValue) {
                if (!NAME.matches(rawName)) return null
                val entry = rawEntry as? JsonObject ?: return null
                val content = entry.string("content") ?: return null
                if (content.length > MAX_PLACEHOLDER_CONTENT_CHARS) return null
                val name = rawName.lowercase(Locale.ROOT)
                if (placeholders.put(name, content) != null) return null
            }
            return placeholders
        }

        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

/**
 * Chrome message formatting: `$1`..`$9` substitutions, `$name$` placeholders, `$$` as a literal
 * dollar, and `options.escapeLt` escaping `<` only in the message's own literal text.
 *
 * Unresolved references are preserved verbatim instead of being silently replaced with an empty
 * string; this keeps a missing substitution visible to the extension author.
 */
internal object MessageFormatter {
    const val MAX_SUBSTITUTIONS: Int = 9
    const val MAX_OUTPUT_CHARS: Int = 1 shl 20

    private val NAME = Regex("[a-zA-Z0-9_@]+")

    fun format(
        message: LocalizedMessage,
        substitutions: List<String>,
        escapeLt: Boolean,
    ): String {
        require(substitutions.size <= MAX_SUBSTITUTIONS) {
            "getMessage accepts at most $MAX_SUBSTITUTIONS substitutions"
        }
        val text = message.message
        val output = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val character = text[index]
            if (character != '$') {
                appendLiteral(output, character, escapeLt)
                index += 1
                continue
            }
            if (index + 1 < text.length && text[index + 1] == '$') {
                output.append('$')
                index += 2
                continue
            }
            if (index + 1 < text.length && text[index + 1] in '1'..'9') {
                val substitution = text[index + 1] - '1'
                if (substitution < substitutions.size) {
                    output.append(substitutions[substitution])
                } else {
                    output.append('$').append(text[index + 1])
                }
                index += 2
                continue
            }
            val closing = text.indexOf('$', index + 1)
            if (closing > index + 1) {
                val name = text.substring(index + 1, closing)
                if (NAME.matches(name)) {
                    val content = message.placeholders[name.lowercase(Locale.ROOT)]
                    if (content != null) {
                        output.append(expandPlaceholderContent(content, substitutions))
                    } else {
                        appendLiteralRange(output, text, index, closing + 1, escapeLt)
                    }
                    index = closing + 1
                    continue
                }
            }
            appendLiteral(output, '$', escapeLt)
            index += 1
        }
        require(output.length <= MAX_OUTPUT_CHARS) {
            "localized message exceeds $MAX_OUTPUT_CHARS characters"
        }
        return output.toString()
    }

    /** Placeholder content may reference numbered substitutions; named placeholders do not nest. */
    private fun expandPlaceholderContent(content: String, substitutions: List<String>): String {
        val output = StringBuilder(content.length)
        var index = 0
        while (index < content.length) {
            val character = content[index]
            if (character == '$' && index + 1 < content.length) {
                val next = content[index + 1]
                if (next == '$') {
                    output.append('$')
                    index += 2
                    continue
                }
                if (next in '1'..'9') {
                    val substitution = next - '1'
                    if (substitution < substitutions.size) {
                        output.append(substitutions[substitution])
                    } else {
                        output.append('$').append(next)
                    }
                    index += 2
                    continue
                }
            }
            output.append(character)
            index += 1
        }
        require(output.length <= MAX_OUTPUT_CHARS) {
            "localized message exceeds $MAX_OUTPUT_CHARS characters"
        }
        return output.toString()
    }

    private fun appendLiteral(output: StringBuilder, character: Char, escapeLt: Boolean) {
        if (escapeLt && character == '<') output.append("&lt;") else output.append(character)
    }

    private fun appendLiteralRange(
        output: StringBuilder,
        text: String,
        start: Int,
        end: Int,
        escapeLt: Boolean,
    ) {
        for (index in start until end) appendLiteral(output, text[index], escapeLt)
    }
}
