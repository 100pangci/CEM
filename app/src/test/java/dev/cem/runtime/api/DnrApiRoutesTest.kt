package dev.cem.runtime.api

import dev.cem.contract.InstallationRef
import dev.cem.network.dnr.DnrDecision
import dev.cem.network.dnr.DnrExtensionAuthority
import dev.cem.network.dnr.DnrExtensionService
import dev.cem.network.dnr.DnrPersistence
import dev.cem.network.dnr.RequestDetails
import dev.cem.network.dnr.ResourceType
import dev.cem.network.dnr.dnrAuthority
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.install.installZip
import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.storage.StorageService
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DnrApiRoutesTest {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var store: InstallationStore
    private lateinit var extension: InstalledExtension
    private lateinit var service: DnrExtensionService
    private lateinit var module: RuntimeApiModule
    private var authority: DnrExtensionAuthority? = null

    private val blockingRule =
        """{"id":1,"priority":1,"action":{"type":"block"},"condition":{"urlFilter":"||ads.test","resourceTypes":["script"]}}"""

    @Before
    fun setUp() {
        val installRoot = temporary.newFolder("install").toPath()
        val persistenceRoot = temporary.newFolder("dnr").toPath()
        store = InstallationStore(installRoot)
        service = DnrExtensionService(
            persistence = DnrPersistence(persistenceRoot),
            access = { authority },
        )
        extension = installZip(
            store,
            manifest = """{"manifest_version":3,"name":"DNR API Fixture","version":"1.0","permissions":["declarativeNetRequest"],"declarative_net_request":{"rule_resources":[{"id":"base","enabled":true,"path":"rules/base.json"}]}}""",
            files = mapOf(
                "content.js" to "".toByteArray(),
                "rules/base.json" to "[$blockingRule]".toByteArray(),
            ),
            granted = setOf("declarativeNetRequest"),
        )
        extension = store.setEnabled(extension.id, true)
        authority = extension.dnrAuthority()
        module = RuntimeApiModule(
            storage = StorageService(LocalStorage(Files.createDirectories(temporary.newFolder("storage").toPath()))),
            dnr = service,
        )
        module.synchronizeDnr(extension)
    }

    @Test
    fun dynamicAndSessionRoutesMutateTheActiveServiceAndApplyDecisionRules() {
        val dynamicRequest = RequestDetails("https://dynamic.test/a.js", ResourceType.SCRIPT)
        assertFalse(service.evaluate(dynamicRequest) is DnrDecision.Block)
        val dynamicRule = blockingRule.replace("ads.test", "dynamic.test")
        invoke(
            caller(),
            "declarativeNetRequest.updateDynamicRules",
            JsonArray(listOf(buildJsonObject { put("addRules", JsonArray(listOf(Json.parseToJsonElement(dynamicRule)))) })),
        )

        val dynamic = value(invoke(caller(), "declarativeNetRequest.getDynamicRules")).jsonArray
        assertEquals(1, dynamic.size)
        assertEquals(1, dynamic[0].jsonObject["id"]!!.jsonPrimitive.content.toInt())
        assertTrue(service.evaluate(dynamicRequest) is DnrDecision.Block)

        val filtered = value(
            invoke(
                caller(),
                "declarativeNetRequest.getDynamicRules",
                JsonArray(listOf(buildJsonObject { put("ruleIds", JsonArray(listOf(JsonPrimitive(9)))) })),
            ),
        ).jsonArray
        assertTrue(filtered.isEmpty())

        val sessionRule = blockingRule.replace("\"id\":1", "\"id\":2").replace("ads.test", "tracker.test")
        invoke(
            caller(),
            "declarativeNetRequest.updateSessionRules",
            JsonArray(listOf(buildJsonObject { put("addRules", JsonArray(listOf(Json.parseToJsonElement(sessionRule)))) })),
        )
        assertEquals(
            1,
            value(invoke(caller(), "declarativeNetRequest.getSessionRules")).jsonArray.size,
        )
        assertTrue(
            service.evaluate(RequestDetails("https://tracker.test/a.js", ResourceType.SCRIPT)) is DnrDecision.Block,
        )
    }

    @Test
    fun staticRuleManagementRoutesUseTheInstalledSnapshot() {
        assertEquals(
            listOf(JsonPrimitive("base")),
            value(invoke(caller(), "declarativeNetRequest.getEnabledRulesets")).jsonArray.toList(),
        )
        invoke(
            caller(),
            "declarativeNetRequest.updateStaticRules",
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("rulesetId", "base")
                        put("disableRuleIds", JsonArray(listOf(JsonPrimitive(1))))
                    },
                ),
            ),
        )
        assertEquals(
            listOf(JsonPrimitive(1)),
            value(
                invoke(
                    caller(),
                    "declarativeNetRequest.getDisabledRuleIds",
                    JsonArray(listOf(buildJsonObject { put("rulesetId", "base") })),
                ),
            ).jsonArray.toList(),
        )
        assertFalse(
            service.evaluate(RequestDetails("https://ads.test/a.js", ResourceType.SCRIPT)) is DnrDecision.Block,
        )

        invoke(
            caller(),
            "declarativeNetRequest.updateEnabledRulesets",
            JsonArray(listOf(buildJsonObject { put("disableRulesetIds", JsonArray(listOf(JsonPrimitive("base")))) })),
        )
        assertTrue(value(invoke(caller(), "declarativeNetRequest.getEnabledRulesets")).jsonArray.isEmpty())
    }

    @Test
    fun apiSurfaceRequiresTrustedContextAndCurrentDnrAuthority() {
        val trusted = caller(trusted = true)
        val untrusted = caller(trusted = false)
        assertTrue("declarativeNetRequest.getDynamicRules" in dispatcher.registeredMethods(trusted))
        assertFalse("declarativeNetRequest.getDynamicRules" in dispatcher.registeredMethods(untrusted))
        assertFalse("declarativeNetRequest.getMatchedRules" in dispatcher.registeredMethods(trusted))
        assertEquals(
            "PERMISSION_DENIED",
            rejected(untrusted, "declarativeNetRequest.getDynamicRules"),
        )

        val stale = caller(trusted = true, generation = extension.generation + 1)
        assertFalse("declarativeNetRequest.getDynamicRules" in dispatcher.registeredMethods(stale))
        assertEquals("PERMISSION_DENIED", rejected(stale, "declarativeNetRequest.getDynamicRules"))

        authority = null
        assertFalse("declarativeNetRequest.getDynamicRules" in dispatcher.registeredMethods(trusted))
        assertEquals("PERMISSION_DENIED", rejected(trusted, "declarativeNetRequest.getDynamicRules"))
    }

    private fun caller(
        trusted: Boolean = true,
        generation: Long = extension.generation,
    ) = FakeApiCaller(
        scope = testScope(extension.id, generation).copy(
            installation = InstallationRef(extension.identity, generation),
        ),
        storagePartition = testPartition(extension.id),
        trustedContext = trusted,
        manifestJson = extension.manifestJson,
    )

    private val dispatcher: ApiDispatcher<ExtensionApiCaller>
        get() = ApiDispatcher(module.routes(), contextAllows = module::contextAllows) { _, _ -> true }

    private fun invoke(
        caller: ExtensionApiCaller,
        method: String,
        args: JsonArray = JsonArray(emptyList()),
    ): ApiResult {
        val wire = buildJsonObject {
            put("method", method)
            put("args", args)
        }.toString()
        return dispatcher.dispatch(caller, wire, { code -> throw DispatchRejected(code) }) { authority, operation, parsed ->
            operation.invoke(authority, parsed)
        }
    }

    private fun rejected(caller: ExtensionApiCaller, method: String): String = try {
        invoke(caller, method)
        throw AssertionError("expected $method to be rejected")
    } catch (rejected: DispatchRejected) {
        rejected.code
    }

    private fun value(result: ApiResult) = (result as ApiResult.Value).value
}
