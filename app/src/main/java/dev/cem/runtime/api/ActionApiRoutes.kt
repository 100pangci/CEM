package dev.cem.runtime.api

import dev.cem.runtime.action.ActionColor
import dev.cem.runtime.action.ActionIcon
import dev.cem.runtime.action.ActionService
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `action` state methods. `onClicked`, `onUserSettingsChanged`, `getUserSettings` and `openPopup`
 * require host browser UI and are deliberately not registered.
 *
 * Every method accepts Chrome's optional `tabId`. CEM cannot bind a trusted tab identity yet, so a
 * present tab id is rejected with API_UNAVAILABLE instead of being applied to the global state.
 * A null/missing tab id means the global action, which is fully backed by [ActionService].
 */
internal fun actionApiRoutes(action: ActionService): List<ApiRoute<ExtensionApiCaller>> = listOf(
    apiRoute("action.setBadgeText", null, 1..1) { caller, args ->
        val details = args.objectAt(0, "details")
        requireGlobalAction(details)
        action.setBadgeText(caller.storagePartition, optionalText(details, "text"))
        ApiResult.Value(JsonNull)
    },
    apiRoute("action.getBadgeText", null, 1..1) { caller, args ->
        requireGlobalAction(args.objectAt(0, "details"))
        ApiResult.Value(JsonPrimitive(action.badgeText(caller.storagePartition)))
    },
    apiRoute("action.setBadgeBackgroundColor", null, 1..1) { caller, args ->
        val details = args.objectAt(0, "details")
        requireGlobalAction(details)
        action.setBadgeBackgroundColor(
            caller.storagePartition,
            ActionColor.parse(details["color"] ?: throw IllegalArgumentException("details.color is required")),
        )
        ApiResult.Value(JsonNull)
    },
    apiRoute("action.getBadgeBackgroundColor", null, 1..1) { caller, args ->
        requireGlobalAction(args.objectAt(0, "details"))
        ApiResult.Value(action.badgeBackgroundColor(caller.storagePartition).toJsonArray())
    },
    apiRoute("action.setBadgeTextColor", null, 1..1) { caller, args ->
        val details = args.objectAt(0, "details")
        requireGlobalAction(details)
        action.setBadgeTextColor(
            caller.storagePartition,
            ActionColor.parse(details["color"] ?: throw IllegalArgumentException("details.color is required")),
        )
        ApiResult.Value(JsonNull)
    },
    apiRoute("action.getBadgeTextColor", null, 1..1) { caller, args ->
        requireGlobalAction(args.objectAt(0, "details"))
        ApiResult.Value(action.badgeTextColor(caller.storagePartition).toJsonArray())
    },
    apiRoute("action.setTitle", null, 1..1) { caller, args ->
        val details = args.objectAt(0, "details")
        requireGlobalAction(details)
        action.setTitle(caller.storagePartition, details.string("title", "details"))
        ApiResult.Value(JsonNull)
    },
    apiRoute("action.getTitle", null, 1..1) { caller, args ->
        requireGlobalAction(args.objectAt(0, "details"))
        val title = action.titleOrNull(caller.storagePartition)
            ?: manifestActionString(caller, "default_title")
            ?: ""
        ApiResult.Value(JsonPrimitive(title))
    },
    apiRoute("action.setPopup", null, 1..1) { caller, args ->
        val details = args.objectAt(0, "details")
        requireGlobalAction(details)
        action.setPopup(caller.storagePartition, details.string("popup", "details"))
        ApiResult.Value(JsonNull)
    },
    apiRoute("action.getPopup", null, 1..1) { caller, args ->
        requireGlobalAction(args.objectAt(0, "details"))
        val popup = action.popupOrNull(caller.storagePartition)
            ?: manifestActionString(caller, "default_popup")
            ?: ""
        ApiResult.Value(JsonPrimitive(popup))
    },
    apiRoute("action.setIcon", null, 1..1) { caller, args ->
        val details = args.objectAt(0, "details")
        requireGlobalAction(details)
        if (details.hasNonNull("imageData")) {
            throw ApiFailureException(
                ApiErrors.API_UNAVAILABLE,
                "action.setIcon imageData requires a host icon backend",
            )
        }
        val icon = parseIcon(caller, details["path"])
        action.setIcon(caller.storagePartition, icon)
        ApiResult.Value(JsonNull)
    },
    apiRoute("action.enable", null, 0..1) { caller, args ->
        requireGlobalTabArgument(args)
        action.setEnabled(caller.storagePartition, true)
        ApiResult.Value(JsonNull)
    },
    apiRoute("action.disable", null, 0..1) { caller, args ->
        requireGlobalTabArgument(args)
        action.setEnabled(caller.storagePartition, false)
        ApiResult.Value(JsonNull)
    },
    apiRoute("action.isEnabled", null, 0..1) { caller, args ->
        requireGlobalTabArgument(args)
        ApiResult.Value(JsonPrimitive(action.isEnabled(caller.storagePartition)))
    },
)

private fun requireGlobalAction(details: JsonObject) {
    if (details.hasNonNull("tabId")) {
        throw ApiFailureException(
            ApiErrors.API_UNAVAILABLE,
            "tab-scoped action state requires a host tabs backend",
        )
    }
}

private fun requireGlobalTabArgument(args: JsonArray) {
    val value = args.firstOrNull() ?: return
    if (value is JsonNull) return
    val tabId = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
        ?: throw IllegalArgumentException("tabId must be an integer")
    require(tabId >= 0) { "tabId must be non-negative" }
    throw ApiFailureException(
        ApiErrors.API_UNAVAILABLE,
        "tab-scoped action state requires a host tabs backend",
    )
}

private fun optionalText(details: JsonObject, key: String): String {
    val value = details[key] ?: return ""
    if (value is JsonNull) return ""
    return value.stringOrNull() ?: throw IllegalArgumentException("details.$key must be a string")
}

private fun parseIcon(caller: ExtensionApiCaller, value: kotlinx.serialization.json.JsonElement?): ActionIcon {
    return when (value) {
        null, is JsonNull -> throw IllegalArgumentException("details.path is required")
        is JsonPrimitive -> {
            val path = value.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("details.path must be a string or an object")
            requireResource(caller, path)
            ActionIcon.Single(path)
        }
        is JsonObject -> {
            val paths = LinkedHashMap<String, String>()
            for ((size, entry) in value) {
                val path = entry.stringOrNull()
                    ?: throw IllegalArgumentException("details.path.$size must be a string")
                requireResource(caller, path)
                paths[size] = path
            }
            ActionIcon.Sized(paths)
        }
        else -> throw IllegalArgumentException("details.path must be a string or an object")
    }
}

private fun requireResource(caller: ExtensionApiCaller, path: String) {
    if (!caller.hasExtensionResource(path)) {
        throw IllegalArgumentException("icon path is not part of this extension installation")
    }
}

private fun manifestActionString(caller: ExtensionApiCaller, key: String): String? =
    (caller.manifestJson["action"] as? JsonObject)?.stringOrNull(key)
