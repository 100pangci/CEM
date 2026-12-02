package dev.cem.runtime.api

import dev.cem.runtime.storage.StorageAccessDeniedException
import dev.cem.runtime.storage.StorageAccessLevel
import dev.cem.runtime.storage.StorageArea
import dev.cem.runtime.storage.StorageService
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Builds one runtime route from a lambda without exposing the generic operation wrapper. */
internal fun apiRoute(
    method: String,
    permission: String?,
    arguments: IntRange,
    operation: (ExtensionApiCaller, JsonArray) -> ApiResult,
): ApiRoute<ExtensionApiCaller> = ApiRoute(method, permission, arguments, ApiOperation(operation))

/**
 * `storage.local` and `storage.session` with one shared wire shape.
 *
 * The dispatcher already proved the manifest granted `storage`; this layer still applies the
 * per-area access level before touching data. Mutations return [ApiResult.StorageChanged] with the
 * Chrome area name so the owner can deliver `storage.onChanged(changes, areaName)`.
 */
internal fun storageApiRoutes(storage: StorageService): List<ApiRoute<ExtensionApiCaller>> = buildList {
    for (area in StorageArea.entries) {
        val prefix = "storage.${area.wireName}"
        add(
            apiRoute("$prefix.get", "storage", 0..1) { caller, args ->
                requireStorageAccess(storage, area, caller)
                ApiResult.Value(
                    storage.get(
                        area,
                        caller.storagePartition,
                        args.firstOrNull() ?: JsonNull,
                    ),
                )
            },
        )
        add(
            apiRoute("$prefix.getKeys", "storage", 0..0) { caller, _ ->
                requireStorageAccess(storage, area, caller)
                ApiResult.Value(JsonArray(storage.getKeys(area, caller.storagePartition).map(::JsonPrimitive)))
            },
        )
        add(
            apiRoute("$prefix.getBytesInUse", "storage", 0..1) { caller, args ->
                requireStorageAccess(storage, area, caller)
                ApiResult.Value(
                    JsonPrimitive(
                        storage.getBytesInUse(
                            area,
                            caller.storagePartition,
                            args.firstOrNull() ?: JsonNull,
                        ),
                    ),
                )
            },
        )
        add(
            apiRoute("$prefix.set", "storage", 1..1) { caller, args ->
                requireStorageAccess(storage, area, caller)
                val values = args[0] as? JsonObject
                    ?: throw IllegalArgumentException("storage values must be an object")
                ApiResult.StorageChanged(
                    storage.set(area, caller.storagePartition, values),
                    area.wireName,
                )
            },
        )
        add(
            apiRoute("$prefix.remove", "storage", 1..1) { caller, args ->
                requireStorageAccess(storage, area, caller)
                ApiResult.StorageChanged(
                    storage.remove(area, caller.storagePartition, args[0]),
                    area.wireName,
                )
            },
        )
        add(
            apiRoute("$prefix.clear", "storage", 0..0) { caller, _ ->
                requireStorageAccess(storage, area, caller)
                ApiResult.StorageChanged(
                    storage.clear(area, caller.storagePartition),
                    area.wireName,
                )
            },
        )
    }

    add(
        apiRoute("storage.session.setAccessLevel", "storage", 1..1) { caller, args ->
            requireStorageAccess(storage, StorageArea.SESSION, caller)
            val options = args[0] as? JsonObject
                ?: throw IllegalArgumentException("access options must be an object")
            val level = options.stringOrNull("accessLevel")
                ?.let(StorageAccessLevel::fromWireName)
                ?: throw IllegalArgumentException("accessLevel is not a supported value")
            storage.setAccessLevel(StorageArea.SESSION, caller.storagePartition, level)
            ApiResult.Value(JsonNull)
        },
    )
}

private fun requireStorageAccess(
    storage: StorageService,
    area: StorageArea,
    caller: ExtensionApiCaller,
) {
    try {
        storage.requireAccess(area, caller.storagePartition, caller.trustedContext)
    } catch (_: StorageAccessDeniedException) {
        throw ApiFailureException(ApiErrors.PERMISSION_DENIED)
    }
}
