package dev.cem.runtime.scripting

import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallPaths
import dev.cem.runtime.manifest.InvalidMatchPatternException
import dev.cem.runtime.manifest.MatchPattern
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Strict JSON codec for the userScripts values CEM persists.
 *
 * Unknown fields are rejected rather than ignored: a caller must not be able to register a
 * script whose execution semantics CEM does not understand. All text, array-count and match
 * pattern bounds are enforced here, before any value reaches the registry or disk.
 */
internal object UserScriptsCodec {
    private val SCRIPT_KEYS = setOf(
        "id",
        "matches",
        "excludeMatches",
        "includeGlobs",
        "excludeGlobs",
        "js",
        "runAt",
        "world",
        "worldId",
        "allFrames",
    )
    private val SOURCE_KEYS = setOf("code", "file")
    private val WORLD_KEYS = setOf("worldId", "csp", "messaging")
    private val ID = Regex("[A-Za-z0-9_.:-]{1,128}")
    private val WORLD_ID = Regex("[A-Za-z0-9_-]{1,64}")

    fun parseRegisteredScript(
        element: JsonElement,
        limits: UserScriptsLimits = UserScriptsLimits.DEFAULT,
        requireId: Boolean,
    ): UserScriptsResult<RegisteredUserScript> {
        val script = element as? JsonObject
            ?: return invalid("\$", "user script must be an object")
        val unknown = script.keys.firstOrNull { it !in SCRIPT_KEYS }
        if (unknown != null) return invalid("\$.$unknown", "unsupported user script field '$unknown'")

        val id: String = when (val value = script["id"]) {
            null -> if (requireId) {
                return invalid("\$.id", "id is required for update")
            } else {
                UUID.randomUUID().toString()
            }
            is JsonPrimitive -> {
                val text = value.takeIf { it.isString }?.content
                    ?: return invalid("\$.id", "id must be a string")
                if (!ID.matches(text) || text.length > limits.maxIdChars) {
                    return invalid("\$.id", "id must match [A-Za-z0-9_.:-] and be at most ${limits.maxIdChars} characters")
                }
                text
            }
            else -> return invalid("\$.id", "id must be a string")
        }

        val matches = when (val parsed = readMatchPatterns(script["matches"], "\$.matches", limits)) {
            is UserScriptsResult.Failure -> return parsed
            is UserScriptsResult.Success -> parsed.value
        }
        val excludeMatches = when (val parsed = readMatchPatterns(script["excludeMatches"], "\$.excludeMatches", limits)) {
            is UserScriptsResult.Failure -> return parsed
            is UserScriptsResult.Success -> parsed.value
        }
        val includeGlobs = when (val parsed = readGlobs(script["includeGlobs"], "\$.includeGlobs", limits)) {
            is UserScriptsResult.Failure -> return parsed
            is UserScriptsResult.Success -> parsed.value
        }
        val excludeGlobs = when (val parsed = readGlobs(script["excludeGlobs"], "\$.excludeGlobs", limits)) {
            is UserScriptsResult.Failure -> return parsed
            is UserScriptsResult.Success -> parsed.value
        }
        val js = when (val parsed = readSources(script["js"], limits)) {
            is UserScriptsResult.Failure -> return parsed
            is UserScriptsResult.Success -> parsed.value
        }
        val runAt = when (val value = script["runAt"]) {
            null -> UserScriptRunAt.DOCUMENT_IDLE
            is JsonPrimitive -> {
                val text = value.takeIf { it.isString }?.content
                    ?: return invalid("\$.runAt", "runAt must be a string")
                if (text !in UserScriptRunAt.ALL) {
                    return invalid("\$.runAt", "runAt must be document_start, document_end or document_idle")
                }
                text
            }
            else -> return invalid("\$.runAt", "runAt must be a string")
        }
        val world = when (val value = script["world"]) {
            null -> UserScriptWorlds.USER_SCRIPT
            is JsonPrimitive -> {
                val text = value.takeIf { it.isString }?.content
                    ?: return invalid("\$.world", "world must be a string")
                if (text !in UserScriptWorlds.ALL) {
                    return invalid("\$.world", "world must be MAIN or USER_SCRIPT")
                }
                text
            }
            else -> return invalid("\$.world", "world must be a string")
        }
        val worldId = when (val value = script["worldId"]) {
            null -> null
            is JsonPrimitive -> {
                val text = value.takeIf { it.isString }?.content
                    ?: return invalid("\$.worldId", "worldId must be a string")
                if (!WORLD_ID.matches(text) || text.length > limits.maxWorldIdChars) {
                    return invalid("\$.worldId", "worldId is not a valid world id")
                }
                if (world == UserScriptWorlds.MAIN) {
                    return invalid("\$.worldId", "worldId is only valid with the USER_SCRIPT world")
                }
                text
            }
            else -> return invalid("\$.worldId", "worldId must be a string")
        }
        val allFrames = when (val value = script["allFrames"]) {
            null -> false
            is JsonPrimitive -> value.booleanOrNull
                ?: return invalid("\$.allFrames", "allFrames must be a boolean")
            else -> return invalid("\$.allFrames", "allFrames must be a boolean")
        }

        val totalChars = matches.sumOf { it.length } + excludeMatches.sumOf { it.length } +
            includeGlobs.sumOf { it.length } + excludeGlobs.sumOf { it.length } +
            js.sumOf { (it.code?.length ?: it.file?.length ?: 0) }
        if (totalChars > limits.maxScriptChars) {
            return invalid("\$", "user script is $totalChars characters; limit is ${limits.maxScriptChars}")
        }
        return UserScriptsResult.Success(
            RegisteredUserScript(
                id = id,
                matches = matches,
                excludeMatches = excludeMatches,
                includeGlobs = includeGlobs,
                excludeGlobs = excludeGlobs,
                js = js,
                runAt = runAt,
                world = world,
                worldId = worldId,
                allFrames = allFrames,
            ),
        )
    }

    fun parseWorldConfiguration(
        element: JsonElement,
        limits: UserScriptsLimits = UserScriptsLimits.DEFAULT,
    ): UserScriptsResult<UserScriptWorldConfiguration> {
        val properties = element as? JsonObject
            ?: return invalid("\$", "world properties must be an object")
        val unknown = properties.keys.firstOrNull { it !in WORLD_KEYS }
        if (unknown != null) return invalid("\$.$unknown", "unsupported world property '$unknown'")
        val worldId = when (val value = properties["worldId"]) {
            null -> UserScriptWorlds.USER_SCRIPT
            is JsonPrimitive -> {
                val text = value.takeIf { it.isString }?.content
                    ?: return invalid("\$.worldId", "worldId must be a string")
                if (!WORLD_ID.matches(text) || text.length > limits.maxWorldIdChars) {
                    return invalid("\$.worldId", "worldId is not a valid world id")
                }
                text
            }
            else -> return invalid("\$.worldId", "worldId must be a string")
        }
        val csp = when (val value = properties["csp"]) {
            null -> null
            is JsonPrimitive -> {
                val text = value.takeIf { it.isString }?.content
                    ?: return invalid("\$.csp", "csp must be a string")
                if (text.length > limits.maxCspChars || text.any { it.isISOControl() }) {
                    return invalid("\$.csp", "csp exceeds its bounds")
                }
                text
            }
            else -> return invalid("\$.csp", "csp must be a string")
        }
        val messaging = when (val value = properties["messaging"]) {
            null -> null
            is JsonPrimitive -> value.booleanOrNull
                ?: return invalid("\$.messaging", "messaging must be a boolean")
            else -> return invalid("\$.messaging", "messaging must be a boolean")
        }
        return UserScriptsResult.Success(UserScriptWorldConfiguration(worldId, csp, messaging))
    }

    fun encode(script: RegisteredUserScript): JsonObject = buildJsonObject {
        put("id", script.id)
        if (script.matches.isNotEmpty()) put("matches", strings(script.matches))
        if (script.excludeMatches.isNotEmpty()) put("excludeMatches", strings(script.excludeMatches))
        if (script.includeGlobs.isNotEmpty()) put("includeGlobs", strings(script.includeGlobs))
        if (script.excludeGlobs.isNotEmpty()) put("excludeGlobs", strings(script.excludeGlobs))
        put(
            "js",
            buildJsonArray {
                for (source in script.js) {
                    add(
                        buildJsonObject {
                            source.code?.let { put("code", it) }
                            source.file?.let { put("file", it) }
                        },
                    )
                }
            },
        )
        put("runAt", script.runAt)
        put("world", script.world)
        script.worldId?.let { put("worldId", it) }
        put("allFrames", script.allFrames)
    }

    fun encode(config: UserScriptWorldConfiguration): JsonObject = buildJsonObject {
        put("worldId", config.worldId)
        config.csp?.let { put("csp", it) }
        config.messaging?.let { put("messaging", it) }
    }

    private fun readMatchPatterns(
        element: JsonElement?,
        path: String,
        limits: UserScriptsLimits,
    ): UserScriptsResult<List<String>> {
        val values = when (val parsed = readStrings(element, path, limits.maxMatchesPerScript, limits.maxPatternChars)) {
            is UserScriptsResult.Failure -> return parsed
            is UserScriptsResult.Success -> parsed.value
        }
        values.forEachIndexed { index, pattern ->
            try {
                MatchPattern.parse(pattern, limits.maxPatternChars)
            } catch (exception: InvalidMatchPatternException) {
                return invalid("$path[$index]", "invalid match pattern: ${exception.message}")
            }
        }
        return UserScriptsResult.Success(values)
    }

    private fun readGlobs(
        element: JsonElement?,
        path: String,
        limits: UserScriptsLimits,
    ): UserScriptsResult<List<String>> {
        val values = when (val parsed = readStrings(element, path, limits.maxGlobsPerScript, limits.maxGlobChars)) {
            is UserScriptsResult.Failure -> return parsed
            is UserScriptsResult.Success -> parsed.value
        }
        values.forEachIndexed { index, glob ->
            if (UserScriptGlob.parse(glob, limits) == null) {
                return invalid("$path[$index]", "invalid glob")
            }
        }
        return UserScriptsResult.Success(values)
    }

    private fun readStrings(
        element: JsonElement?,
        path: String,
        maxCount: Int,
        maxChars: Int,
    ): UserScriptsResult<List<String>> {
        if (element == null) return UserScriptsResult.Success(emptyList())
        val array = element as? JsonArray ?: return invalid(path, "field must be an array")
        if (array.size > maxCount) return invalid(path, "array has ${array.size} entries; limit is $maxCount")
        val values = ArrayList<String>(array.size)
        val seen = HashSet<String>()
        array.forEachIndexed { index, value ->
            val primitive = value as? JsonPrimitive
            if (primitive == null || primitive is JsonNull || !primitive.isString) {
                return invalid("$path[$index]", "entry must be a string")
            }
            val text = primitive.content
            if (text.isEmpty() || text.length > maxChars) {
                return invalid("$path[$index]", "entry length is invalid")
            }
            if (text.any { it.isISOControl() }) {
                return invalid("$path[$index]", "entry contains control characters")
            }
            if (!seen.add(text)) return invalid("$path[$index]", "duplicate entry")
            values += text
        }
        return UserScriptsResult.Success(values)
    }

    private fun readSources(
        element: JsonElement?,
        limits: UserScriptsLimits,
    ): UserScriptsResult<List<UserScriptSource>> {
        if (element == null) return invalid("\$.js", "js is required")
        val array = element as? JsonArray ?: return invalid("\$.js", "js must be an array")
        if (array.isEmpty()) return invalid("\$.js", "js must contain at least one source")
        if (array.size > limits.maxSourcesPerScript) {
            return invalid("\$.js", "js has ${array.size} entries; limit is ${limits.maxSourcesPerScript}")
        }
        val sources = ArrayList<UserScriptSource>(array.size)
        array.forEachIndexed { index, value ->
            val source = value as? JsonObject
                ?: return invalid("\$.js[$index]", "script source must be an object")
            val unknown = source.keys.firstOrNull { it !in SOURCE_KEYS }
            if (unknown != null) return invalid("\$.js[$index].$unknown", "unsupported script source field '$unknown'")
            val code = (source["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val file = (source["file"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if ((code == null) == (file == null)) {
                return invalid("\$.js[$index]", "exactly one of code or file is required")
            }
            if (code != null) {
                if (code.isEmpty() || code.length > limits.maxSourceChars) {
                    return invalid("\$.js[$index].code", "code length is invalid")
                }
            } else {
                val path = file!!
                if (path.length > limits.maxPatternChars) {
                    return invalid("\$.js[$index].file", "file path is too long")
                }
                try {
                    InstallPaths.normalizeFilePath(path, InstallLimits())
                } catch (_: InstallException) {
                    return invalid("\$.js[$index].file", "file must be an extension-relative resource path")
                }
            }
            sources += UserScriptSource(code = code, file = file)
        }
        return UserScriptsResult.Success(sources)
    }

    private fun strings(values: List<String>): JsonArray = buildJsonArray {
        values.forEach { add(JsonPrimitive(it)) }
    }

    private fun invalid(path: String, message: String): UserScriptsResult.Failure =
        UserScriptsResult.Failure(UserScriptsError.INVALID_ARGUMENT, message, path)
}
