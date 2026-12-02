package dev.cem.runtime.api

import dev.cem.runtime.action.ActionService
import dev.cem.runtime.alarms.AlarmsService
import dev.cem.runtime.contextmenus.ContextMenusService
import dev.cem.runtime.locale.I18nService
import dev.cem.runtime.storage.StorageService

/**
 * Drop-in route module for the owner of `ExtensionRuntime`.
 *
 * Insertion contract:
 * 1. `ExtensionRuntime`'s private endpoint type implements [ExtensionApiCaller]
 *    (`scope`, `manifestJson`, `storagePartition`, `trustedContext`,
 *    `hasExtensionResource`, and optionally a verified `extensionResourceBase`).
 * 2. Type the dispatcher as `ApiDispatcher<ExtensionApiCaller>` and replace the inline
 *    `storage.local.*` routes with [routes]; do not register both.
 * 3. Map [ApiResult.StorageChanged.areaName] to the `storage.onChanged` area argument, and deliver
 *    `session` events only to endpoints where
 *    `StorageService.allows(SESSION, partition, endpoint.trustedContext)` is true.
 * 4. Catch [ApiFailureException] and return its `code` in the existing error envelope before the
 *    generic `IllegalArgumentException` -> `INVALID_ARGUMENTS` mapping.
 * 5. Call [AlarmsService.poll] from a bounded host scheduler and deliver `alarms.onAlarm` to live
 *    endpoints in the matching [dev.cem.runtime.storage.StoragePartition]; call the services'
 *    `clearExtension`/`purgeExtension` lifecycle hooks when an installation is replaced,
 *    disabled or uninstalled.
 */
internal class RuntimeApiModule(
    val storage: StorageService,
    val platformInfo: PlatformInfo = PlatformInfo.detect(),
    val i18n: I18nService = I18nService(),
    val action: ActionService = ActionService(),
    val alarms: AlarmsService = AlarmsService(),
    val contextMenus: ContextMenusService = ContextMenusService(),
) {
    fun routes(): List<ApiRoute<ExtensionApiCaller>> = buildList {
        addAll(storageApiRoutes(storage))
        addAll(runtimeApiRoutes(platformInfo))
        addAll(i18nApiRoutes(i18n))
        addAll(actionApiRoutes(action))
        addAll(alarmsApiRoutes(alarms))
        addAll(contextMenusApiRoutes(contextMenus))
    }

    fun registeredMethods(): Set<String> = routes().mapTo(linkedSetOf()) { it.method }
}
