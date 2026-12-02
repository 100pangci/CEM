package dev.cem.runtime.locale

import java.util.Locale

/**
 * Chrome-compatible `_locales` directory selection.
 *
 * Chrome walks a small fallback chain: exact language-script-region, language-region, and then the
 * extension's `default_locale`. CEM additionally accepts script-only directories because many
 * English and Chinese extensions ship `en`, `zh_CN` and `zh_TW` style folders. The returned values
 * always use `_` separators, matching `_locales` directory names.
 */
internal object LocaleTags {
    private val DIRECTORY = Regex("[a-zA-Z]{2,8}(?:_[a-zA-Z0-9]{2,8}){0,3}")

    private val RIGHT_TO_LEFT = setOf(
        "ar", "arc", "ckb", "dv", "fa", "he", "iw", "ji", "ku", "nqo", "ps", "sd", "ug", "ur", "yi",
    )

    fun normalizeDirectory(value: String?): String? {
        val candidate = value?.replace('-', '_') ?: return null
        return candidate.takeIf(DIRECTORY::matches)
    }

    fun candidates(uiLanguage: Locale, defaultLocale: String?): List<String> = buildList {
        val language = when (uiLanguage.language.lowercase(Locale.ROOT)) {
            "iw" -> "he"
            "in" -> "id"
            "ji" -> "yi"
            else -> uiLanguage.language.lowercase(Locale.ROOT)
        }
        val script = uiLanguage.script
        val region = uiLanguage.country.uppercase(Locale.ROOT)

        fun addCandidate(vararg parts: String) {
            val directory = parts.filter(String::isNotEmpty).joinToString("_")
            if (DIRECTORY.matches(directory) && directory !in this) add(directory)
        }

        if (language.isNotEmpty() && language != "und") {
            addCandidate(language, script, region)
            // Chrome extensions commonly use zh_CN / zh_TW instead of script subtags.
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
        }
        normalizeDirectory(defaultLocale)?.let { if (it !in this) add(it) }
    }

    fun languageTag(locale: Locale): String = locale.toLanguageTag()

    /** Chrome's `@@ui_locale` style: `en`, `en_US`, or `zh_CN`. */
    fun underscored(locale: Locale): String {
        val language = locale.language.lowercase(Locale.ROOT).ifEmpty { "en" }
        val region = locale.country.uppercase(Locale.ROOT)
        return if (region.isEmpty()) language else "${language}_$region"
    }

    fun isRightToLeft(locale: Locale): Boolean =
        locale.language.lowercase(Locale.ROOT) in RIGHT_TO_LEFT
}
