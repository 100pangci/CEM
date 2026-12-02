package dev.cem.runtime.action

import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Chrome `extensionTypes.ColorArray`: four integers in `[0, 255]` ordered RGBA.
 *
 * Chrome accepts CSS color strings. CEM implements the documented hex forms plus `rgb()` and
 * `rgba()` integer forms; any other CSS syntax is rejected instead of being stored unchanged.
 */
internal data class ActionColor(
    val red: Int,
    val green: Int,
    val blue: Int,
    val alpha: Int,
) {
    init {
        require(red in 0..255) { "red must be in 0..255" }
        require(green in 0..255) { "green must be in 0..255" }
        require(blue in 0..255) { "blue must be in 0..255" }
        require(alpha in 0..255) { "alpha must be in 0..255" }
    }

    fun toJsonArray(): JsonArray = JsonArray(
        listOf(JsonPrimitive(red), JsonPrimitive(green), JsonPrimitive(blue), JsonPrimitive(alpha)),
    )

    companion object {
        /** Transparent black, Chrome's unset representation for action colors. */
        val TRANSPARENT: ActionColor = ActionColor(0, 0, 0, 0)

        private val HEX = Regex("#([0-9a-fA-F]+)")
        private val RGB_FUNCTION = Regex(
            "(?i)rgba?\\(\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})\\s*(?:,\\s*(\\d+(?:\\.\\d+)?)\\s*)?\\)",
        )

        fun parse(element: JsonElement): ActionColor {
            if (element is JsonArray) return parseArray(element)
            val text = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("color must be a CSS string or an array of four integers")
            return parseString(text.trim())
        }

        private fun parseArray(array: JsonArray): ActionColor {
            require(array.size == 4) { "color arrays must contain exactly four integers" }
            val values = array.map { element ->
                val primitive = element as? JsonPrimitive
                    ?: throw IllegalArgumentException("color components must be integers")
                require(!primitive.isString) { "color components must be integers" }
                primitive.content.toIntOrNull()
                    ?: throw IllegalArgumentException("color components must be integers")
            }
            return ActionColor(values[0], values[1], values[2], values[3])
        }

        private fun parseString(text: String): ActionColor {
            HEX.matchEntire(text)?.let { return parseHex(it.groupValues[1]) }
            RGB_FUNCTION.matchEntire(text)?.let { match ->
                val red = match.groupValues[1].toInt()
                val green = match.groupValues[2].toInt()
                val blue = match.groupValues[3].toInt()
                val alpha = match.groupValues[4].takeIf { it.isNotEmpty() }?.toDouble() ?: 1.0
                val alphaByte = when {
                    alpha in 0.0..1.0 -> (alpha * 255.0).roundToInt()
                    alpha in 1.0..255.0 -> alpha.roundToInt()
                    else -> throw IllegalArgumentException("alpha must be between 0 and 255")
                }
                return ActionColor(red, green, blue, alphaByte)
            }
            throw IllegalArgumentException("unsupported CSS color value")
        }

        private fun parseHex(hex: String): ActionColor {
            fun component(from: Int, to: Int): Int = hex.substring(from, to).toInt(16)
            return when (hex.length) {
                3 -> ActionColor(
                    component(0, 1) * 17,
                    component(1, 2) * 17,
                    component(2, 3) * 17,
                    255,
                )
                4 -> ActionColor(
                    component(0, 1) * 17,
                    component(1, 2) * 17,
                    component(2, 3) * 17,
                    component(3, 4) * 17,
                )
                6 -> ActionColor(
                    component(0, 2),
                    component(2, 4),
                    component(4, 6),
                    255,
                )
                8 -> ActionColor(
                    component(0, 2),
                    component(2, 4),
                    component(4, 6),
                    component(6, 8),
                )
                else -> throw IllegalArgumentException("hex colors must use 3, 4, 6 or 8 digits")
            }
        }
    }
}
