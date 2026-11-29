package dev.cem.ui

import dev.cem.runtime.install.crx.ChromeWebStore

/**
 * Text handed over by an Android `ACTION_SEND` (`text/plain`) intent.
 *
 * [id] only makes repeated shares of the same text observable. The text is a
 * draft for the store dialog; it is never fetched until the user confirms.
 */
internal data class SharedTextDraft(val id: Long, val text: String)

/**
 * Offline validation of Chrome Web Store references.
 *
 * The store package is the single source of truth for accepted references and
 * returns the canonical extension id. Parsing here is only offline
 * classification; URLs are never requested until the user confirms.
 */
internal object StoreReference {
    private const val MAX_REFERENCE_CHARS = 1024
    private val EXTENSION_ID_IN_TEXT = Regex("(?<![A-Za-z0-9_-])[a-p]{32}(?![A-Za-z0-9_-])")
    private val HTTPS_URL = Regex("https://[^\\s<>\"']+", RegexOption.IGNORE_CASE)
    private const val TRAILING_PUNCTUATION = ".,;:!?)]}>\"'"

    /** Returns the canonical extension id for a store URL or id, or null. */
    fun parse(raw: String): String? = runCatching {
        ChromeWebStore.parseReference(raw.trim().take(MAX_REFERENCE_CHARS))
    }.getOrNull()

    /**
     * Chooses what to prefill in the store dialog for shared text. A store URL
     * or bare id embedded in the text wins; otherwise the bounded text itself
     * is shown so the user can edit or discard it. This inspects text only.
     */
    fun draftFromSharedText(raw: String): String {
        val bounded = raw.trim().take(MAX_REFERENCE_CHARS)
        val url = HTTPS_URL.findAll(bounded)
            .map { it.value.trimEnd { character -> character in TRAILING_PUNCTUATION } }
            .firstOrNull { parse(it) != null }
        if (url != null) return url
        EXTENSION_ID_IN_TEXT.find(bounded)?.let { return it.value }
        return bounded
    }
}
