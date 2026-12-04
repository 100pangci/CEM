package dev.cem.runtime.api

import dev.cem.runtime.action.ActionService
import dev.cem.runtime.alarms.AlarmsService
import dev.cem.runtime.contextmenus.ContextMenusService
import dev.cem.runtime.locale.I18nService
import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.storage.StorageService
import dev.cem.runtime.scripting.UserScriptsAccess
import dev.cem.runtime.scripting.UserScriptsPersistence
import dev.cem.runtime.scripting.UserScriptsRegistry
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.InstallationRef
import java.nio.file.Files
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.function.ThrowingRunnable
import org.junit.rules.TemporaryFolder

class RuntimeApiModuleTest {
    @get:Rule val temporary = TemporaryFolder()

    private var now = 1_000_000L

    private fun module(
        menus: ContextMenusService = ContextMenusService(),
        userScripts: UserScriptsRegistry? = null,
    ): RuntimeApiModule = RuntimeApiModule(
        storage = StorageService(
            LocalStorage(Files.createDirectories(temporary.newFolder().toPath())),
        ),
        platformInfo = PlatformInfo("android", "arm64"),
        i18n = I18nService(
            Locale.forLanguageTag("en-US"),
            listOf(Locale.forLanguageTag("en-US"), Locale.forLanguageTag("en")),
        ),
        action = ActionService(),
        alarms = AlarmsService(clock = { now }),
        contextMenus = menus,
        userScripts = userScripts,
    )

    private fun manifest(): JsonObject = buildJsonObject {
        put("version", "1.2.3")
        put("default_locale", "en")
        put("action", buildJsonObject {
            put("default_title", "Default title")
            put("default_popup", "popup.html")
        })
    }

    private fun caller(
        extensionId: String = "abcdefghijklmnop",
        trusted: Boolean = false,
        base: String? = null,
        withI18n: Boolean = false,
        withIcon: Boolean = false,
    ): FakeApiCaller {
        val resources = buildMap {
            if (withI18n) {
                put(
                    "_locales/en/messages.json",
                    """{"hello": {"message": "Hello ${'$'}1"}}""".toByteArray(Charsets.UTF_8),
                )
            }
            if (withIcon) put("icons/a.png", byteArrayOf(1, 2, 3))
        }
        return FakeApiCaller(
            scope = testScope(extensionId),
            storagePartition = testPartition(extensionId),
            trustedContext = trusted,
            extensionResourceBase = base,
            manifestJson = manifest(),
            resources = resources,
        )
    }

    private fun value(result: ApiResult): kotlinx.serialization.json.JsonElement =
        (result as ApiResult.Value).value

    private fun apiFailure(block: () -> Unit): String =
        assertThrows(ApiFailureException::class.java, ThrowingRunnable { block() }).code

    @Test
    fun runtimeMetadataRoutesReturnInstalledValues() {
        val module = module()
        val platform = value(dispatch(module, caller(), "runtime.getPlatformInfo")).jsonObject
        assertEquals("android", platform["os"]!!.jsonPrimitive.content)
        assertEquals("arm64", platform["arch"]!!.jsonPrimitive.content)

        assertEquals(
            "1.2.3",
            value(dispatch(module, caller(), "runtime.getVersion")).jsonPrimitive.content,
        )
        assertEquals(
            manifest(),
            value(dispatch(module, caller(), "runtime.getManifest")),
        )
    }

    @Test
    fun runtimeGetUrlRequiresAVerifiedResourceBase() {
        val module = module()
        val untrusted = caller()
        assertEquals(
            ApiErrors.API_UNAVAILABLE,
            apiFailure {
                dispatch(module, untrusted, "runtime.getURL", JsonArray(listOf(JsonPrimitive("a.html"))))
            },
        )
        assertEquals(
            ApiErrors.API_UNAVAILABLE,
            apiFailure {
                dispatch(
                    module,
                    caller(base = "https://example.test/"),
                    "runtime.getURL",
                    JsonArray(listOf(JsonPrimitive("a.html"))),
                )
            },
        )

        val verified = caller(base = "chrome-extension://abcdefghijklmnop/")
        assertEquals(
            "chrome-extension://abcdefghijklmnop/a.html",
            value(
                dispatch(
                    module,
                    verified,
                    "runtime.getURL",
                    JsonArray(listOf(JsonPrimitive("/a.html"))),
                ),
            ).jsonPrimitive.content,
        )
    }

    @Test
    fun storageRoutesApplyChromeAccessLevelsAndReportTheAreaName() {
        val module = module()
        val untrusted = caller()
        val localChange = dispatch(
            module,
            untrusted,
            "storage.local.set",
            JsonArray(listOf(buildJsonObject { put("k", 1) })),
        ) as ApiResult.StorageChanged
        assertEquals("local", localChange.areaName)
        assertEquals(
            JsonPrimitive(1),
            value(dispatch(module, untrusted, "storage.local.get")).jsonObject["k"],
        )

        assertEquals(
            ApiErrors.PERMISSION_DENIED,
            apiFailure { dispatch(module, untrusted, "storage.session.get") },
        )
        assertEquals(
            ApiErrors.PERMISSION_DENIED,
            apiFailure {
                dispatch(
                    module,
                    untrusted,
                    "storage.session.setAccessLevel",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("accessLevel", "TRUSTED_AND_UNTRUSTED_CONTEXTS")
                            },
                        ),
                    ),
                )
            },
        )

        val trusted = caller(trusted = true)
        dispatch(
            module,
            trusted,
            "storage.session.setAccessLevel",
            JsonArray(
                listOf(buildJsonObject { put("accessLevel", "TRUSTED_AND_UNTRUSTED_CONTEXTS") }),
            ),
        )
        val sessionChange = dispatch(
            module,
            untrusted,
            "storage.session.set",
            JsonArray(listOf(buildJsonObject { put("s", 2) })),
        ) as ApiResult.StorageChanged
        assertEquals("session", sessionChange.areaName)
        assertEquals(
            JsonPrimitive(2),
            value(dispatch(module, untrusted, "storage.session.get")).jsonObject["s"],
        )
        assertEquals(
            listOf(JsonPrimitive("s")),
            value(dispatch(module, untrusted, "storage.session.getKeys")).jsonArray.toList(),
        )
        assertEquals(
            2,
            value(
                dispatch(
                    module,
                    untrusted,
                    "storage.session.getBytesInUse",
                    JsonArray(listOf(JsonPrimitive("s"))),
                ),
            ).jsonPrimitive.int,
        )
    }

    @Test
    fun actionRoutesSupportGlobalStateAndRejectTabScopedState() {
        val module = module()
        dispatch(
            module,
            caller(),
            "action.setBadgeText",
            JsonArray(listOf(buildJsonObject { put("text", "7") })),
        )
        assertEquals(
            "7",
            value(
                dispatch(
                    module,
                    caller(),
                    "action.getBadgeText",
                    JsonArray(listOf(buildJsonObject { })),
                ),
            ).jsonPrimitive.content,
        )

        dispatch(
            module,
            caller(),
            "action.setBadgeBackgroundColor",
            JsonArray(listOf(buildJsonObject { put("color", "#0F0") })),
        )
        assertEquals(
            listOf(JsonPrimitive(0), JsonPrimitive(255), JsonPrimitive(0), JsonPrimitive(255)),
            value(
                dispatch(
                    module,
                    caller(),
                    "action.getBadgeBackgroundColor",
                    JsonArray(listOf(buildJsonObject { })),
                ),
            ).jsonArray.toList(),
        )

        assertEquals(
            "Default title",
            value(
                dispatch(
                    module,
                    caller(extensionId = "other_extension"),
                    "action.getTitle",
                    JsonArray(listOf(buildJsonObject { })),
                ),
            ).jsonPrimitive.content,
        )
        dispatch(
            module,
            caller(),
            "action.setTitle",
            JsonArray(listOf(buildJsonObject { put("title", "Mine") })),
        )
        assertEquals(
            "Mine",
            value(
                dispatch(
                    module,
                    caller(),
                    "action.getTitle",
                    JsonArray(listOf(buildJsonObject { })),
                ),
            ).jsonPrimitive.content,
        )

        assertEquals(
            ApiErrors.API_UNAVAILABLE,
            apiFailure {
                dispatch(
                    module,
                    caller(),
                    "action.setBadgeText",
                    JsonArray(listOf(buildJsonObject { put("text", "x"); put("tabId", 1) })),
                )
            },
        )
        assertEquals(
            ApiErrors.API_UNAVAILABLE,
            apiFailure {
                dispatch(module, caller(), "action.isEnabled", JsonArray(listOf(JsonPrimitive(1))))
            },
        )

        dispatch(
            module,
            caller(withIcon = true),
            "action.setIcon",
            JsonArray(listOf(buildJsonObject { put("path", "icons/a.png") })),
        )
        assertThrows(IllegalArgumentException::class.java) {
            dispatch(
                module,
                caller(withIcon = true),
                "action.setIcon",
                JsonArray(listOf(buildJsonObject { put("path", "icons/missing.png") })),
            )
        }
    }

    @Test
    fun alarmsRoutesRequirePermissionAndDurablePersistence() {
        val module = module()
        assertEquals(
            "PERMISSION_DENIED",
            dispatchRejection(
                module,
                caller(),
                "alarms.getAll",
                granted = emptySet(),
            ),
        )

        dispatch(
            module,
            caller(),
            "alarms.create",
            JsonArray(
                listOf(
                    JsonPrimitive("job"),
                    buildJsonObject {
                        put("delayInMinutes", 1)
                        put("persistAcrossSessions", false)
                    },
                ),
            ),
        )
        val alarm = value(
            dispatch(
                module,
                caller(),
                "alarms.get",
                JsonArray(listOf(JsonPrimitive("job"))),
            ),
        ).jsonObject
        assertEquals("job", alarm["name"]!!.jsonPrimitive.content)
        assertEquals(now + 60_000, alarm["scheduledTime"]!!.jsonPrimitive.content.toLong())

        assertEquals(
            ApiErrors.API_UNAVAILABLE,
            apiFailure {
                dispatch(
                    module,
                    caller(),
                    "alarms.create",
                    JsonArray(
                        listOf(
                            JsonPrimitive("persistent"),
                            buildJsonObject { put("delayInMinutes", 1) },
                        ),
                    ),
                )
            },
        )
        assertEquals(
            JsonPrimitive(true),
            value(dispatch(module, caller(), "alarms.clearAll")),
        )
    }

    @Test
    fun contextMenusRoutesOwnTheValidatedTree() {
        val menus = ContextMenusService()
        val module = module(menus)
        val created = value(
            dispatch(
                module,
                caller(),
                "contextMenus.create",
                JsonArray(listOf(buildJsonObject { put("title", "Search") })),
            ),
        ).jsonPrimitive
        assertTrue(!created.isString)
        assertEquals(1, menus.items(testPartition()).size)

        dispatch(
            module,
            caller(),
            "contextMenus.update",
            JsonArray(listOf(created, buildJsonObject { put("title", "Find") })),
        )
        assertEquals("Find", menus.items(testPartition()).single().title)
        dispatch(module, caller(), "contextMenus.removeAll")
        assertTrue(menus.items(testPartition()).isEmpty())

        assertEquals(
            "PERMISSION_DENIED",
            dispatchRejection(
                module,
                caller(),
                "contextMenus.removeAll",
                granted = emptySet(),
            ),
        )
    }

    @Test
    fun i18nRoutesUseCatalogResources() {
        val module = module()
        assertEquals(
            "Hello Bob",
            value(
                dispatch(
                    module,
                    caller(withI18n = true),
                    "i18n.getMessage",
                    JsonArray(
                        listOf(
                            JsonPrimitive("hello"),
                            JsonArray(listOf(JsonPrimitive("Bob"))),
                        ),
                    ),
                ),
            ).jsonPrimitive.content,
        )
        assertEquals(
            "en-US",
            value(dispatch(module, caller(), "i18n.getUILanguage")).jsonPrimitive.content,
        )
        assertEquals(
            listOf("en-US", "en"),
            value(dispatch(module, caller(), "i18n.getAcceptLanguages")).jsonArray
                .map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun userScriptsManagementRoutesPersistStateAndRequireTrustedAuthorizedContexts() {
        val extensionId = "abcdefghijklmnop"
        var access: UserScriptsAccess? = UserScriptsAccess(
            installation = InstallationRef(ExtensionInstallation(extensionId, "installation-$extensionId"), 1),
            enabled = true,
            apiPermissions = setOf("userScripts"),
        )
        val root = Files.createDirectories(temporary.newFolder("user-scripts").toPath())
        val registry = UserScriptsRegistry(
            UserScriptsPersistence(root),
            access = { requestedId -> if (requestedId == extensionId) access else null },
        )
        val module = module(userScripts = registry)
        val trusted = caller(extensionId = extensionId, trusted = true)
        val grants = setOf("userScripts")
        fun script(code: String) = buildJsonObject {
            put("id", "tm-main")
            put("matches", JsonArray(listOf(JsonPrimitive("*://example.com/*"))))
            put("js", JsonArray(listOf(buildJsonObject { put("code", code) })))
        }

        assertTrue("userScripts.register" in module.registeredMethods())
        dispatch(
            module,
            trusted,
            "userScripts.register",
            JsonArray(listOf(JsonArray(listOf(script("globalThis.tm = 1"))))),
            grants,
        )
        assertEquals(
            "globalThis.tm = 1",
            value(dispatch(module, trusted, "userScripts.getScripts", granted = grants))
                .jsonArray.single().jsonObject["js"]!!.jsonArray.single().jsonObject["code"]!!.jsonPrimitive.content,
        )

        dispatch(
            module,
            trusted,
            "userScripts.update",
            JsonArray(listOf(JsonArray(listOf(script("globalThis.tm = 2"))))),
            grants,
        )
        assertEquals(
            "globalThis.tm = 2",
            value(dispatch(module, trusted, "userScripts.getScripts", granted = grants))
                .jsonArray.single().jsonObject["js"]!!.jsonArray.single().jsonObject["code"]!!.jsonPrimitive.content,
        )

        dispatch(
            module,
            trusted,
            "userScripts.configureWorld",
            JsonArray(listOf(buildJsonObject {
                put("worldId", "tm-world")
                put("messaging", false)
            })),
            grants,
        )
        assertEquals(
            "tm-world",
            value(dispatch(module, trusted, "userScripts.getWorldConfigurations", granted = grants))
                .jsonArray.single().jsonObject["worldId"]!!.jsonPrimitive.content,
        )
        dispatch(
            module,
            trusted,
            "userScripts.resetWorldConfiguration",
            JsonArray(listOf(JsonPrimitive("tm-world"))),
            grants,
        )
        assertTrue(
            value(dispatch(module, trusted, "userScripts.getWorldConfigurations", granted = grants))
                .jsonArray.isEmpty(),
        )

        dispatch(
            module,
            trusted,
            "userScripts.unregister",
            JsonArray(listOf(buildJsonObject {
                put("ids", JsonArray(listOf(JsonPrimitive("tm-main"))))
            })),
            grants,
        )
        assertTrue(value(dispatch(module, trusted, "userScripts.getScripts", granted = grants)).jsonArray.isEmpty())
        assertEquals(
            "API_UNAVAILABLE",
            dispatchRejection(module, trusted, "userScripts.execute", granted = grants),
        )
        val contextAwareDispatcher = ApiDispatcher(
            module.routes(),
            contextAllows = module::contextAllows,
            hasGrant = { _, permission -> permission in grants },
        )
        val untrustedWire = buildJsonObject {
            put("method", "userScripts.getScripts")
            put("args", JsonArray(emptyList()))
        }.toString()
        assertEquals(
            ApiErrors.PERMISSION_DENIED,
            contextAwareDispatcher.dispatch(
                caller(extensionId = extensionId),
                untrustedWire,
                { code -> code },
            ) { _, _, _ -> "unexpected" },
        )
        assertEquals(
            ApiErrors.PERMISSION_DENIED,
            dispatchRejection(module, trusted, "userScripts.getScripts", granted = emptySet()),
        )

        access = access?.copy(enabled = false)
        assertEquals(
            ApiErrors.PERMISSION_DENIED,
            apiFailure { dispatch(module, trusted, "userScripts.getScripts", granted = grants) },
        )
    }

    @Test
    fun registeredMethodsCoverTheNewNamespaces() {
        val methods = module().registeredMethods()
        assertTrue("storage.session.getKeys" in methods)
        assertTrue("storage.session.setAccessLevel" in methods)
        assertTrue("runtime.getPlatformInfo" in methods)
        assertTrue("i18n.getMessage" in methods)
        assertTrue("action.setBadgeText" in methods)
        assertTrue("alarms.create" in methods)
        assertTrue("contextMenus.create" in methods)
        assertTrue("runtime.getURL" in methods)
    }
}
