package dev.cem.runtime.api

import dev.cem.runtime.locale.I18nService
import dev.cem.runtime.locale.MessageFormatter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `i18n` methods with catalog-based semantics. `getMessage` and `getUILanguage` are synchronous
 * in Chrome, so synchronous hosts may prefer the metadata snapshot from [I18nService.snapshot].
 */
internal fun i18nApiRoutes(i18n: I18nService): List<ApiRoute<ExtensionApiCaller>> = listOf(
    apiRoute("i18n.getMessage", null, 1..3) { caller, args ->
        val name = args.stringAt(0, "messageName")
        if (name.length > MAX_MESSAGE_NAME_CHARS) {
            throw IllegalArgumentException("messageName is too long")
        }
        val substitutions = parseSubstitutions(args)
        val escapeLt = parseOptions(args)
        ApiResult.Value(
            JsonPrimitive(i18n.getMessage(caller, name, substitutions, escapeLt)),
        )
    },
    apiRoute("i18n.getUILanguage", null, 0..0) { _, _ ->
        ApiResult.Value(JsonPrimitive(i18n.getUILanguage()))
    },
    apiRoute("i18n.getAcceptLanguages", null, 0..0) { _, _ ->
        ApiResult.Value(stringArray(i18n.getAcceptLanguages()))
    },
)

private const val MAX_MESSAGE_NAME_CHARS = 4_096

private fun parseSubstitutions(args: JsonArray): List<String> {
    if (args.size < 2) return emptyList()
    return when (val value = args[1]) {
        is JsonNull -> emptyList()
        is JsonPrimitive -> {
            if (!value.isString) throw IllegalArgumentException("substitutions must be a string")
            listOf(value.content)
        }
        is JsonArray -> {
            if (value.size > MessageFormatter.MAX_SUBSTITUTIONS) {
                throw IllegalArgumentException(
                    "getMessage accepts at most ${MessageFormatter.MAX_SUBSTITUTIONS} substitutions",
                )
            }
            value.mapIndexed { index, element ->
                element.stringOrNull()
                    ?: throw IllegalArgumentException("substitutions[$index] must be a string")
            }
        }
        else -> throw IllegalArgumentException("substitutions must be a string or an array of strings")
    }
}

private fun parseOptions(args: JsonArray): Boolean {
    if (args.size < 3) return false
    return when (val value = args[2]) {
        is JsonNull -> false
        is JsonObject -> value.booleanOrNull("escapeLt")
            ?: if (value.containsKey("escapeLt")) {
                throw IllegalArgumentException("options.escapeLt must be a boolean")
            } else {
                false
            }
        else -> throw IllegalArgumentException("options must be an object")
    }
}
