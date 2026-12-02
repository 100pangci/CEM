package dev.cem.runtime.install

import dev.cem.contract.JsonScanResult
import dev.cem.contract.StrictJsonPreScan
import dev.cem.runtime.manifest.ManifestLimits
import java.util.Locale
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Presentation only: the signed bytes and the runtime manifest are never rewritten. */
internal data class ExtensionDisplayMetadata(val name: String, val description: String?) {
    companion object {
        const val MAX_DESCRIPTION_CHARS = 4_096
        private const val MAX_CATALOG_BYTES = 512L * 1024
        private const val MAX_CATALOG_DEPTH = 16
        private val localeDirectory = Regex("[a-zA-Z]{2,8}(?:_[a-zA-Z0-9]{2,8}){0,3}")
        private val variableName = Regex("[a-zA-Z0-9_@]+")
        private const val MESSAGE_START = "__MSG_"

        fun resolve(manifest: JsonObject, resources: ResourceSnapshot, locale: Locale): ExtensionDisplayMetadata {
            val name = checkNotNull(manifest.string("name")) // Already validated by the installer.
            val description = manifest.string("description")?.takeIf(::isDisplayDescription)
            if (MESSAGE_START !in name && (description == null || MESSAGE_START !in description)) {
                return ExtensionDisplayMetadata(name, description)
            }
            val defaultLocale = manifest.string("default_locale")?.replace('-', '_')
                ?.takeIf(localeDirectory::matches)
                ?: return ExtensionDisplayMetadata(name, description)
            val catalogs = localeCandidates(locale, defaultLocale).map { directory ->
                lazy { readCatalog(resources, directory) }
            }
            fun resolveField(raw: String, maxChars: Int, valid: (String) -> Boolean): String {
                if (MESSAGE_START !in raw) return raw
                val resolved = mutableMapOf<String, String?>()
                return substitute(raw, MESSAGE_START, "__", maxChars) { key ->
                    resolved.getOrPut(key) {
                        catalogs.firstNotNullOfOrNull { catalog ->
                            (catalog.value?.get(key) as? JsonObject)?.let { decodeMessage(it, maxChars) }?.takeIf(valid)
                        }
                    }
                }?.takeIf(valid) ?: raw
            }
            return ExtensionDisplayMetadata(
                resolveField(name, ManifestLimits.DEFAULT.maxNameChars) { value ->
                    value.isNotBlank() && value.none { it.isISOControl() || it.isBidiOverride() }
                },
                description?.let { resolveField(it, MAX_DESCRIPTION_CHARS, ::isDisplayDescription) },
            )
        }

        private fun localeCandidates(locale: Locale, defaultLocale: String): List<String> = buildList {
            val language = when (locale.language) {
                "iw" -> "he"
                "in" -> "id"
                "ji" -> "yi"
                else -> locale.language
            }
            val script = locale.script
            val region = locale.country
            fun addCandidate(vararg parts: String) {
                val directory = parts.filter(String::isNotEmpty).joinToString("_")
                if (localeDirectory.matches(directory) && directory !in this) add(directory)
            }
            addCandidate(language, script, region)
            // Many Chrome extensions use zh_CN / zh_TW rather than script tags.
            if (region.isNotEmpty()) addCandidate(language, region)
            if (script.isNotEmpty()) addCandidate(language, script)
            if (language == "zh") {
                val regionAlias = when (script) {
                    "Hant" -> "TW"
                    "Hans" -> "CN"
                    else -> if (region in setOf("TW", "HK", "MO")) "TW" else "CN"
                }
                addCandidate(language, regionAlias)
            }
            addCandidate(language)
            addCandidate(defaultLocale)
        }

        private fun readCatalog(resources: ResourceSnapshot, locale: String): Map<String, JsonElement>? {
            val text = try {
                val bytes = resources.readBounded("_locales/$locale/messages.json", MAX_CATALOG_BYTES) ?: return null
                InstallSupport.decodeUtf8(bytes, InstallFailure.INVALID_TEXT, "locale catalog").removePrefix("\uFEFF")
            } catch (_: InstallException) {
                // Missing or broken optional presentation data cannot hide a previously installed row.
                // The snapshot reader never returns bytes that failed integrity checks.
                return null
            }
            if (StrictJsonPreScan.scan(text, MAX_CATALOG_DEPTH) != JsonScanResult.Ok) return null
            val catalog = try {
                Json.parseToJsonElement(text) as? JsonObject ?: return null
            } catch (_: SerializationException) {
                return null
            }
            val byName = hashMapOf<String, JsonElement>()
            for ((name, value) in catalog) {
                if (variableName.matches(name) && byName.put(name.lowercase(Locale.ROOT), value) != null) return null
            }
            return byName
        }

        private fun decodeMessage(entry: JsonObject, maxChars: Int): String? {
            val message = entry.string("message") ?: return null
            if (message.length > maxChars) return null
            val placeholders = when (val field = entry["placeholders"]) {
                null -> emptyMap()
                is JsonObject -> {
                    val values = hashMapOf<String, String>()
                    for ((name, value) in field) {
                        if (!variableName.matches(name)) return null
                        val content = (value as? JsonObject)?.string("content") ?: return null
                        if (values.put(name.lowercase(Locale.ROOT), content) != null) return null
                    }
                    values
                }
                else -> return null
            }
            return substitute(message, "\$", "\$", maxChars, placeholders::get)
        }

        /** A single bounded pass: inserted text is not interpreted recursively. */
        private fun substitute(
            input: String, start: String, end: String, maxChars: Int, lookup: (String) -> String?,
        ): String? {
            val result = StringBuilder(minOf(input.length, maxChars))
            var search = 0
            var copied = 0
            while (true) {
                val opening = input.indexOf(start, search)
                if (opening < 0) break
                search = opening + start.length
                val closing = input.indexOf(end, search)
                if (closing < 0) break
                val key = input.substring(search, closing)
                if (!variableName.matches(key)) continue
                val replacement = lookup(key.lowercase(Locale.ROOT)) ?: return null
                if (opening - copied + replacement.length > maxChars - result.length) return null
                result.append(input, copied, opening).append(replacement)
                copied = closing + end.length
                search = copied
            }
            if (input.length - copied > maxChars - result.length) return null
            return result.append(input, copied, input.length).toString()
        }

        private fun isDisplayDescription(value: String): Boolean = value.length <= MAX_DESCRIPTION_CHARS &&
            value.none { (it.isISOControl() && it !in "\r\n\t") || it.isBidiOverride() }

        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun Char.isBidiOverride() = this in '\u202A'..'\u202E' || this in '\u2066'..'\u2069'
    }
}
