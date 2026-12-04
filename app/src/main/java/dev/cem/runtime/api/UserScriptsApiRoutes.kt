package dev.cem.runtime.api

import dev.cem.runtime.scripting.UserScriptsError
import dev.cem.runtime.scripting.UserScriptsRegistry
import dev.cem.runtime.scripting.UserScriptsResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * Persistent `userScripts` management methods. `execute` stays unregistered until a verified host
 * can select the requested document and execution world; registering a script never implies that it
 * has been injected.
 */
internal fun userScriptsApiRoutes(
    registry: UserScriptsRegistry,
): List<ApiRoute<ExtensionApiCaller>> = listOf(
    apiRoute("userScripts.register", "userScripts", 1..1) { caller, args ->
        val scripts = args[0] as? JsonArray ?: throw IllegalArgumentException("scripts must be an array")
        unwrapUserScripts(registry.register(caller.extensionId, scripts))
        ApiResult.Value(JsonNull)
    },
    apiRoute("userScripts.update", "userScripts", 1..1) { caller, args ->
        val scripts = args[0] as? JsonArray ?: throw IllegalArgumentException("scripts must be an array")
        unwrapUserScripts(registry.update(caller.extensionId, scripts))
        ApiResult.Value(JsonNull)
    },
    apiRoute("userScripts.unregister", "userScripts", 0..1) { caller, args ->
        val ids = readUserScriptIds(args.firstOrNull())
        unwrapUserScripts(registry.unregister(caller.extensionId, ids))
        ApiResult.Value(JsonNull)
    },
    apiRoute("userScripts.getScripts", "userScripts", 0..1) { caller, args ->
        ApiResult.Value(unwrapUserScripts(registry.getScriptsJson(caller.extensionId, readUserScriptIds(args.firstOrNull()))))
    },
    apiRoute("userScripts.configureWorld", "userScripts", 1..1) { caller, args ->
        unwrapUserScripts(registry.configureWorld(caller.extensionId, args.objectAt(0, "properties")))
        ApiResult.Value(JsonNull)
    },
    apiRoute("userScripts.getWorldConfigurations", "userScripts", 0..0) { caller, _ ->
        ApiResult.Value(unwrapUserScripts(registry.getWorldConfigurationsJson(caller.extensionId)))
    },
    apiRoute("userScripts.resetWorldConfiguration", "userScripts", 0..1) { caller, args ->
        val worldId = args.firstOrNull()?.let { it.stringOrNull() ?: throw IllegalArgumentException("worldId must be a string") }
        unwrapUserScripts(registry.resetWorldConfiguration(caller.extensionId, worldId))
        ApiResult.Value(JsonNull)
    },
)

private fun readUserScriptIds(value: JsonElement?): Set<String>? {
    if (value == null) return null
    val filter = value as? JsonObject ?: throw IllegalArgumentException("filter must be an object")
    if (filter.keys.any { it != "ids" }) throw IllegalArgumentException("filter contains an unsupported property")
    val rawIds = filter["ids"] ?: return null
    val ids = rawIds as? JsonArray ?: throw IllegalArgumentException("filter.ids must be an array")
    if (ids.size > MAX_FILTER_IDS) throw ApiFailureException(ApiErrors.LIMIT_EXCEEDED)
    val result = linkedSetOf<String>()
    ids.forEachIndexed { index, id ->
        val text = id.stringOrNull() ?: throw IllegalArgumentException("filter.ids[$index] must be a string")
        if (text.isEmpty() || text.length > MAX_SCRIPT_ID_CHARS || text.any { it.isISOControl() }) {
            throw IllegalArgumentException("filter.ids[$index] has an invalid value")
        }
        if (!result.add(text)) throw IllegalArgumentException("filter.ids[$index] is duplicated")
    }
    return result
}

private fun <T> unwrapUserScripts(result: UserScriptsResult<T>): T = when (result) {
    is UserScriptsResult.Success -> result.value
    is UserScriptsResult.Failure -> {
        val code = when (result.error) {
            UserScriptsError.UNAUTHORIZED,
            UserScriptsError.PERMISSION_DENIED,
            UserScriptsError.STALE_INSTALLATION,
            -> ApiErrors.PERMISSION_DENIED
            UserScriptsError.LIMIT_EXCEEDED -> ApiErrors.LIMIT_EXCEEDED
            UserScriptsError.INVALID_ARGUMENT,
            UserScriptsError.DUPLICATE_ID,
            UserScriptsError.NOT_FOUND,
            -> ApiErrors.INVALID_ARGUMENTS
            UserScriptsError.STORAGE_ERROR,
            UserScriptsError.CORRUPT_STATE,
            -> ApiErrors.STORAGE_ERROR
        }
        val detail = result.path?.let { "$it: ${result.message}" } ?: result.message
        throw ApiFailureException(code, detail)
    }
}

private const val MAX_FILTER_IDS = 1_000
private const val MAX_SCRIPT_ID_CHARS = 128
