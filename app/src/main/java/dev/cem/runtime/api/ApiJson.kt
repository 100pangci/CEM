package dev.cem.runtime.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Wire-level failures that are part of Chrome's API contract rather than malformed arguments.
 * The dispatcher owner maps [code] to the existing error envelope; it must never translate these
 * into a successful value.
 */
internal class ApiFailureException(
    val code: String,
    message: String? = null,
) : RuntimeException(message ?: code)

internal object ApiErrors {
    const val API_UNAVAILABLE = "API_UNAVAILABLE"
    const val LIMIT_EXCEEDED = "LIMIT_EXCEEDED"
    const val PERMISSION_DENIED = "PERMISSION_DENIED"
    const val INVALID_ARGUMENTS = "INVALID_ARGUMENTS"
    const val STORAGE_ERROR = "STORAGE_ERROR"
}

internal fun JsonElement.stringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.stringOrNull(key: String): String? = this[key]?.stringOrNull()

internal fun JsonObject.string(key: String, what: String): String =
    stringOrNull(key) ?: throw IllegalArgumentException("$what.$key must be a string")

internal fun JsonObject.booleanOrNull(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()

internal fun JsonObject.boolean(key: String, what: String): Boolean =
    booleanOrNull(key) ?: throw IllegalArgumentException("$what.$key must be a boolean")

internal fun JsonObject.longOrNull(key: String): Long? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.content.toLongOrNull()
}

internal fun JsonObject.doubleOrNull(key: String): Double? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val value = primitive.content.toDoubleOrNull() ?: return null
    return value.takeIf { it.isFinite() }
}

internal fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.arrayOrNull(key: String): JsonArray? = this[key] as? JsonArray

internal fun JsonObject.hasNonNull(key: String): Boolean {
    val value = this[key] ?: return false
    return value !is JsonNull
}

internal fun JsonArray.objectAt(index: Int, what: String): JsonObject =
    getOrNull(index) as? JsonObject ?: throw IllegalArgumentException("$what must be an object")

internal fun JsonArray.stringAt(index: Int, what: String): String =
    getOrNull(index)?.stringOrNull() ?: throw IllegalArgumentException("$what must be a string")

internal fun JsonArray.stringListAt(index: Int, what: String): List<String> {
    val array = getOrNull(index) as? JsonArray
        ?: throw IllegalArgumentException("$what must be an array of strings")
    return array.mapIndexed { elementIndex, element ->
        element.stringOrNull() ?: throw IllegalArgumentException("$what[$elementIndex] must be a string")
    }
}

internal fun stringArray(values: Iterable<String>): JsonArray =
    JsonArray(values.map(::JsonPrimitive))

internal fun jsonPrimitiveOrNull(value: String?): JsonElement =
    value?.let(::JsonPrimitive) ?: JsonNull
