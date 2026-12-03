package dev.cem.runtime.locale

import java.io.IOException
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Host-independent `chrome.i18n` semantics.
 *
 * The service resolves the UI locale fallback chain once per extension and caches parsed catalogs.
 * Callers supply the extension's own installation-bound resource reader; message names are
 * case-insensitive and missing messages return `""`, matching Chrome.
 */
internal class I18nService(
    private val uiLanguage: Locale = Locale.getDefault(),
    acceptLanguages: List<Locale> = listOf(Locale.getDefault()),
    private val maxCatalogBytes: Long = MessageCatalog.MAX_BYTES,
) {
    private data class CatalogKey(val installation: dev.cem.contract.InstallationRef, val directory: String)

    private val acceptLanguages: List<Locale> = acceptLanguages.toList()
    private val cacheLock = Any()
    private val catalogs = object : LinkedHashMap<CatalogKey, MessageCatalog?>(32, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<CatalogKey, MessageCatalog?>?,
        ): Boolean = size > MAX_CACHED_CATALOGS
    }

    fun invalidate(installation: dev.cem.contract.InstallationRef) = synchronized(cacheLock) {
        catalogs.keys.removeAll { it.installation == installation }
    }

    fun getUILanguage(): String = LocaleTags.languageTag(uiLanguage)

    fun getAcceptLanguages(): List<String> = acceptLanguages.map(LocaleTags::languageTag)

    fun getMessage(
        extension: LocalizedExtension,
        messageName: String,
        substitutions: List<String> = emptyList(),
        escapeLt: Boolean = false,
    ): String {
        val normalized = messageName.lowercase(Locale.ROOT)
        predefinedMessages(extension).get(normalized)?.let {
            return MessageFormatter.format(it, substitutions, escapeLt)
        }
        val message = findMessage(extension, normalized) ?: return ""
        return MessageFormatter.format(message, substitutions, escapeLt)
    }

    /**
     * Snapshot for metadata-driven JavaScript bindings:
     * `{"uiLanguage": "...", "messages": {"name": {"message": "...", "placeholders": {"x": "$1"}}}}`.
     *
     * The snapshot is all-or-nothing: when the serialized catalog exceeds
     * [MAX_SNAPSHOT_BYTES] the whole value is omitted (null) instead of exposing a partial map.
     * Predefined `@@` messages that can be computed locally are included.
     */
    fun snapshot(extension: LocalizedExtension): JsonObject? {
        val merged = LinkedHashMap<String, LocalizedMessage>()
        for (directory in candidates(extension)) {
            val catalog = catalog(extension, directory) ?: continue
            for ((name, message) in catalog.all()) {
                if (!merged.containsKey(name)) merged[name] = message
            }
        }
        for ((name, message) in predefinedMessages(extension)) {
            merged[name] = message
        }

        val messagesJson = buildJsonObject {
            for ((name, message) in merged) {
                putJsonObject(name) {
                    put("message", message.message)
                    if (message.placeholders.isNotEmpty()) {
                        putJsonObject("placeholders") {
                            for ((placeholder, content) in message.placeholders) {
                                put(placeholder, content)
                            }
                        }
                    }
                }
            }
        }
        val snapshot = buildJsonObject {
            put("uiLanguage", getUILanguage())
            put("messages", messagesJson)
        }
        val bytes = snapshot.toString().toByteArray(Charsets.UTF_8)
        return snapshot.takeIf { bytes.size <= MAX_SNAPSHOT_BYTES }
    }

    private fun findMessage(extension: LocalizedExtension, name: String): LocalizedMessage? {
        for (directory in candidates(extension)) {
            catalog(extension, directory)?.find(name)?.let { return it }
        }
        return null
    }

    private fun candidates(extension: LocalizedExtension): List<String> =
        LocaleTags.candidates(uiLanguage, defaultLocale(extension))

    private fun defaultLocale(extension: LocalizedExtension): String? =
        (extension.manifestJson["default_locale"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content

    private fun catalog(extension: LocalizedExtension, directory: String): MessageCatalog? {
        val key = CatalogKey(extension.installation, directory)
        synchronized(cacheLock) {
            if (catalogs.containsKey(key)) return catalogs[key]
        }
        val catalog = try {
            extension.readExtensionResource(
                "_locales/$directory/messages.json",
                maxCatalogBytes,
            )?.let { MessageCatalog.parse(it, maxCatalogBytes) }
        } catch (_: IOException) {
            null
        }
        synchronized(cacheLock) {
            catalogs[key] = catalog
            return catalog
        }
    }

    private fun predefinedMessages(extension: LocalizedExtension): Map<String, LocalizedMessage> {
        val rightToLeft = LocaleTags.isRightToLeft(uiLanguage)
        val direction = if (rightToLeft) "rtl" else "ltr"
        val reversed = if (rightToLeft) "ltr" else "rtl"
        val startEdge = if (rightToLeft) "right" else "left"
        val endEdge = if (rightToLeft) "left" else "right"
        return mapOf(
            "@@extension_id" to LocalizedMessage(
                extension.installation.installation.extensionId,
            ),
            "@@ui_locale" to LocalizedMessage(LocaleTags.underscored(uiLanguage)),
            "@@bidi_dir" to LocalizedMessage(direction),
            "@@bidi_reversed_dir" to LocalizedMessage(reversed),
            "@@bidi_start_edge" to LocalizedMessage(startEdge),
            "@@bidi_end_edge" to LocalizedMessage(endEdge),
        )
    }

    private companion object {
        const val MAX_CACHED_CATALOGS = 32
        const val MAX_SNAPSHOT_BYTES = 64 * 1024
    }
}
