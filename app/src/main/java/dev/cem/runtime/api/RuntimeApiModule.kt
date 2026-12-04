package dev.cem.runtime.api

import dev.cem.runtime.action.ActionService
import dev.cem.runtime.alarms.AlarmsService
import dev.cem.runtime.contextmenus.ContextMenusService
import dev.cem.runtime.locale.I18nService
import dev.cem.runtime.storage.StorageArea
import dev.cem.runtime.storage.StorageService
import dev.cem.runtime.scripting.UserScriptsRegistry

/** Domain services and context restrictions shared by the authoritative ExtensionRuntime. */
internal class RuntimeApiModule(
    val storage: StorageService,
    val platformInfo: PlatformInfo = PlatformInfo.detect(),
    val i18n: I18nService = I18nService(),
    val action: ActionService = ActionService(),
    val alarms: AlarmsService = AlarmsService(),
    val contextMenus: ContextMenusService = ContextMenusService(),
    val userScripts: UserScriptsRegistry? = null,
) {
    fun routes(): List<ApiRoute<ExtensionApiCaller>> = buildList {
        addAll(storageApiRoutes(storage))
        addAll(runtimeApiRoutes(platformInfo))
        addAll(i18nApiRoutes(i18n))
        addAll(actionApiRoutes(action))
        addAll(alarmsApiRoutes(alarms))
        addAll(contextMenusApiRoutes(contextMenus))
        userScripts?.let { addAll(userScriptsApiRoutes(it)) }
    }

    /** Content script access does not inherit trusted extension-page or worker authority. */
    fun contextAllows(caller: ExtensionApiCaller, method: String): Boolean = when {
        method == "storage.session.setAccessLevel" -> caller.trustedContext
        method.startsWith("storage.session.") -> storage.allows(StorageArea.SESSION, caller.storagePartition, caller.trustedContext)
        method.substringBefore('.') in trustedNamespaces -> caller.trustedContext
        else -> true
    }

    fun registeredMethods(): Set<String> = routes().mapTo(linkedSetOf()) { it.method }

    private companion object {
        val trustedNamespaces = setOf("action", "alarms", "contextMenus", "userScripts")
    }
}
