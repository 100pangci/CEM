package dev.cem.runtime.storage

import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Shared JSON validation and sizing rules for every CEM-owned storage area.
 *
 * `storage.local` persists these values and `storage.session` keeps them in memory, but both must
 * agree on selection syntax, quota accounting and what counts as an ordinary JSON value.
 */
internal const val STORAGE_KEY_SELECTOR_MESSAGE =
    "keys must be a string, an array of strings, an object of defaults, or null"

internal const val STORAGE_MAX_JSON_DEPTH = 64

/** JSON number grammar. Rejects NaN, infinities, leading zeros and other non-JSON literals. */
private val STORAGE_JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

private val STORAGE_STRICT_JSON = Json {
    isLenient = false
    allowTrailingComma = false
    allowComments = false
    allowSpecialFloatingPointValues = false
}

internal sealed interface KeySelection {
    data object All : KeySelection
    data class Keys(val keys: List<String>) : KeySelection
    data class Defaults(val defaults: JsonObject) : KeySelection
}

/**
 * Chrome's `storage.*.get(keys)` selection rules:
 * - `null` returns every stored item;
 * - a string selects one key;
 * - an array selects the present keys from that list;
 * - an object supplies defaults for missing keys.
 */
internal fun parseStorageGetSelector(keys: JsonElement): KeySelection = when (keys) {
    JsonNull -> KeySelection.All
    is JsonPrimitive -> {
        require(keys.isString) { STORAGE_KEY_SELECTOR_MESSAGE }
        requireValidStorageKey(keys.content)
        KeySelection.Keys(listOf(keys.content))
    }
    is JsonArray -> KeySelection.Keys(parseStorageKeyArray(keys))
    is JsonObject -> {
        for (key in keys.keys) {
            requireValidStorageKey(key)
        }
        requireStorageElementText(keys, "storage defaults")
        KeySelection.Defaults(keys)
    }
}

/** Returns null for "all stored items". Rejects the defaults-object form. */
internal fun parseStorageStoredKeySelector(keys: JsonElement): List<String>? = when (keys) {
    JsonNull -> null
    is JsonPrimitive -> {
        require(keys.isString) { STORAGE_KEY_SELECTOR_MESSAGE }
        requireValidStorageKey(keys.content)
        listOf(keys.content)
    }
    is JsonArray -> parseStorageKeyArray(keys)
    else -> throw IllegalArgumentException(STORAGE_KEY_SELECTOR_MESSAGE)
}

/** `storage.*.remove(keys)` accepts only a string or an array of strings. */
internal fun parseStorageRemoveKeys(keys: JsonElement): List<String> = when (keys) {
    is JsonPrimitive -> {
        require(keys.isString) {
            "keys must be a string or an array of strings"
        }
        requireValidStorageKey(keys.content)
        listOf(keys.content)
    }
    is JsonArray -> parseStorageKeyArray(keys)
    else -> throw IllegalArgumentException(
        "keys must be a string or an array of strings",
    )
}

internal fun parseStorageKeyArray(array: JsonArray): List<String> {
    val keys = LinkedHashSet<String>()
    for ((index, element) in array.withIndex()) {
        require(element is JsonPrimitive && element.isString) {
            "keys[$index] must be a string"
        }
        requireValidStorageKey(element.content)
        keys += element.content
    }
    return keys.toList()
}

internal fun requireValidStorageKey(key: String) {
    try {
        strictStorageUtf8Bytes(key)
    } catch (exception: IllegalArgumentException) {
        throw IllegalArgumentException("storage key is not valid Unicode", exception)
    }
}

/** Applies Chrome's selection rules to an already-loaded storage map. */
internal fun selectStorageValues(stored: JsonObject, keys: JsonElement): JsonObject =
    when (val selection = parseStorageGetSelector(keys)) {
        is KeySelection.All -> stored
        is KeySelection.Keys -> {
            val selected = LinkedHashMap<String, JsonElement>()
            for (key in selection.keys) {
                stored[key]?.let { selected[key] = it }
            }
            JsonObject(selected)
        }
        is KeySelection.Defaults -> {
            val selected = LinkedHashMap<String, JsonElement>()
            for ((key, default) in selection.defaults) {
                selected[key] = stored[key] ?: default
            }
            JsonObject(selected)
        }
    }

/**
 * Chrome's documented measurement model: the UTF-8 bytes of each raw key plus the compact,
 * key-sorted JSON encoding of its value. This is deterministic and shared by quota checks and
 * `getBytesInUse`.
 */
internal fun storageTotalBytes(values: JsonObject): Long {
    var total = 0L
    for ((key, value) in values) {
        total += storageEntryBytes(key, value)
    }
    return total
}

internal fun storageEntryBytes(key: String, value: JsonElement): Long =
    key.toByteArray(Charsets.UTF_8).size.toLong() +
        canonicalStorageJson(value).toString().toByteArray(Charsets.UTF_8).size.toLong()

private fun canonicalStorageJson(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> {
        val sorted = LinkedHashMap<String, JsonElement>()
        for ((key, value) in element.entries.sortedBy { it.key }) {
            sorted[key] = canonicalStorageJson(value)
        }
        JsonObject(sorted)
    }
    is JsonArray -> JsonArray(element.map(::canonicalStorageJson))
    else -> element
}

/**
 * Serializes and reparses [element] once to reject values the kotlinx tree can hold but ordinary
 * JSON cannot, and to reject strings that are not valid Unicode. Returns the compact encoding.
 */
internal fun requireStorageElementText(element: JsonElement, what: String): String {
    validateStorageJsonValue(element, what)
    val text = try {
        element.toString()
    } catch (exception: RuntimeException) {
        throw IllegalArgumentException("$what must be ordinary JSON", exception)
    }
    try {
        strictStorageUtf8Bytes(text)
    } catch (exception: IllegalArgumentException) {
        throw IllegalArgumentException("$what must be valid Unicode", exception)
    }

    val reparsed = try {
        STORAGE_STRICT_JSON.parseToJsonElement(text)
    } catch (exception: IllegalArgumentException) {
        throw IllegalArgumentException("$what must be ordinary JSON", exception)
    }
    require(reparsed == element) { "$what must be ordinary JSON" }
    return text
}

/**
 * The kotlinx tree parser accepts some non-JSON literals (for example `NaN`) even when special
 * floating point values are disabled. Validate the tree explicitly so only JSON values reach
 * storage.
 */
internal fun validateStorageJsonValue(
    element: JsonElement,
    what: String,
    depth: Int = 1,
) {
    require(depth <= STORAGE_MAX_JSON_DEPTH) {
        "$what exceeds the maximum JSON depth of $STORAGE_MAX_JSON_DEPTH"
    }
    when (element) {
        is JsonNull -> Unit
        is JsonObject -> {
            for ((key, value) in element) {
                requireValidStorageKey(key)
                validateStorageJsonValue(value, what, depth + 1)
            }
        }
        is JsonArray -> element.forEach {
            validateStorageJsonValue(it, what, depth + 1)
        }
        is JsonPrimitive -> {
            if (element.isString) return
            require(
                STORAGE_JSON_NUMBER.matches(element.content) ||
                    element.content == "true" ||
                    element.content == "false",
            ) { "$what must be ordinary JSON" }
        }
    }
}

internal fun strictStorageUtf8Bytes(text: String): ByteArray {
    val encoder = Charsets.UTF_8.newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
        val encoded = encoder.encode(CharBuffer.wrap(text))
        ByteArray(encoded.remaining()).also { encoded.get(it) }
    } catch (exception: CharacterCodingException) {
        throw IllegalArgumentException("text is not valid Unicode", exception)
    }
}
