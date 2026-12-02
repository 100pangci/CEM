package dev.cem.runtime.api

import dev.cem.runtime.contextmenus.ContextMenusLimitExceededException
import dev.cem.runtime.contextmenus.ContextMenusService
import kotlinx.serialization.json.JsonNull

/**
 * `contextMenus` declaration methods. Display and `onClicked` delivery require a host menu
 * backend; these routes only own the validated per-extension tree. Callers must not claim the
 * menus are visible without such a host capability.
 */
internal fun contextMenusApiRoutes(
    contextMenus: ContextMenusService,
): List<ApiRoute<ExtensionApiCaller>> = listOf(
    apiRoute("contextMenus.create", "contextMenus", 1..1) { caller, args ->
        val properties = args.objectAt(0, "createProperties")
        try {
            ApiResult.Value(contextMenus.create(caller.storagePartition, properties))
        } catch (exception: ContextMenusLimitExceededException) {
            throw ApiFailureException(ApiErrors.LIMIT_EXCEEDED, exception.message)
        }
    },
    apiRoute("contextMenus.update", "contextMenus", 2..2) { caller, args ->
        contextMenus.update(
            caller.storagePartition,
            args[0],
            args.objectAt(1, "updateProperties"),
        )
        ApiResult.Value(JsonNull)
    },
    apiRoute("contextMenus.remove", "contextMenus", 1..1) { caller, args ->
        contextMenus.remove(caller.storagePartition, args[0])
        ApiResult.Value(JsonNull)
    },
    apiRoute("contextMenus.removeAll", "contextMenus", 0..0) { caller, _ ->
        contextMenus.removeAll(caller.storagePartition)
        ApiResult.Value(JsonNull)
    },
)
