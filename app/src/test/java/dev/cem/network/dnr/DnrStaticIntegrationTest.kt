package dev.cem.network.dnr

import dev.cem.contract.InstallationRef
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.install.installZip
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DnrStaticIntegrationTest {
    @Rule
    @JvmField
    val temporary = TemporaryFolder()

    private lateinit var installRoot: Path
    private lateinit var persistenceRoot: Path
    private lateinit var store: InstallationStore
    private var authority: DnrExtensionAuthority? = null

    @Before
    fun setUp() {
        installRoot = temporary.newFolder("install").toPath()
        persistenceRoot = temporary.newFolder("dnr").toPath()
        store = InstallationStore(installRoot)
    }

    private fun manifest(
        name: String = "DNR Fixture",
        resources: List<Triple<String, Boolean, String>> = emptyList(),
        permissions: List<String> = listOf("declarativeNetRequest"),
    ): String {
        val permissionJson = permissions.joinToString(",") { "\"$it\"" }
        val dnr = if (resources.isEmpty()) {
            ""
        } else {
            val entries = resources.joinToString(",") { (id, enabled, path) ->
                """{"id":"$id","enabled":$enabled,"path":"$path"}"""
            }
            ""","declarative_net_request":{"rule_resources":[$entries]}"""
        }
        return """{"manifest_version":3,"name":"$name","version":"1.0","permissions":[$permissionJson]$dnr}"""
    }

    private fun newAuthority(
        extension: InstalledExtension,
        permission: String = "declarativeNetRequest",
    ): DnrExtensionAuthority = DnrExtensionAuthority(
        installation = InstallationRef(extension.identity, extension.generation),
        enabled = true,
        apiPermissions = setOf(permission),
    )

    private fun install(manifest: String, vararg files: Pair<String, String>): InstalledExtension {
        val installed = installZip(
            store,
            manifest = manifest,
            files = files.associate { (path, text) -> path to text.toByteArray() },
        )
        return store.setEnabled(installed.id, true)
    }

    private fun blockRule(id: Int, filter: String): String =
        """{"id":$id,"priority":1,"action":{"type":"block"},"condition":{"urlFilter":"$filter","resourceTypes":["script"]}}"""

    private fun rules(vararg rules: String): String = rules.joinToString(",", "[", "]")

    private fun service(staticLimits: DnrStaticLimits = DnrStaticLimits.DEFAULT): DnrExtensionService =
        DnrExtensionService(
            persistence = DnrPersistence(persistenceRoot, staticLimits),
            access = { authority },
            limits = DnrLimits.DEFAULT,
            staticLimits = staticLimits,
        )

    private fun decision(service: DnrExtensionService, url: String): DnrDecision =
        service.evaluate(RequestDetails(url, ResourceType.SCRIPT))

    private fun dynamicRules(vararg rules: String): JsonArray =
        Json.parseToJsonElement(rules(*rules)) as JsonArray

    @Suppress("UNCHECKED_CAST")
    private fun <T> success(result: DnrServiceResult<T>): T {
        assertTrue("expected success but was $result", result is DnrServiceResult.Success)
        return (result as DnrServiceResult.Success<T>).value
    }

    @Test
    fun loadsOnlyEnabledRulesetsFromTheActualInstallationSnapshot() {
        val extension = install(
            manifest(
                resources = listOf(
                    Triple("base", true, "rules/base.json"),
                    Triple("off", false, "rules/off.json"),
                ),
            ),
            "rules/base.json" to rules(blockRule(1, "||ads.test")),
            "rules/off.json" to "this is not json",
        )
        authority = newAuthority(extension)
        val service = service()

        val activation = service.activate(extension)
        assertTrue("$activation", activation is DnrServiceResult.Success)
        val result = success(activation)
        assertEquals(listOf("base"), result.enabledRulesetIds)
        assertEquals(1, result.staticRuleCount)

        assertTrue(decision(service, "https://ads.test/a.js") is DnrDecision.Block)
        assertTrue(decision(service, "https://example.test/a.js") is DnrDecision.Allow)
    }

    @Test
    fun oneMalformedEnabledRulesetFailsTheWholeExtensionClosed() {
        val extension = install(
            manifest(
                resources = listOf(
                    Triple("base", true, "rules/base.json"),
                    Triple("broken", true, "rules/broken.json"),
                ),
            ),
            "rules/base.json" to rules(blockRule(1, "||ads.test")),
            "rules/broken.json" to "not json",
        )
        authority = newAuthority(extension)
        val service = service()

        val activation = service.activate(extension)
        assertTrue(activation is DnrServiceResult.Failure)
        assertEquals(DnrServiceError.INVALID_ARGUMENT, (activation as DnrServiceResult.Failure).error)
        assertTrue(activation.issues.any { it.path.contains("rule_resources[1]") })
        assertTrue(decision(service, "https://ads.test/a.js") is DnrDecision.Allow)
        assertTrue(service.getDynamicRules(extension.id) is DnrServiceResult.Failure)
    }

    @Test
    fun permissionAndGenerationAreRecheckedThroughTheLiveProvider() {
        val extension = install(
            manifest(resources = listOf(Triple("base", true, "rules/base.json"))),
            "rules/base.json" to rules(blockRule(1, "||ads.test")),
        )
        authority = newAuthority(extension)
        val service = service()
        assertTrue(service.activate(extension) is DnrServiceResult.Success)

        authority = newAuthority(extension).copy(
            installation = InstallationRef(extension.identity, extension.generation + 5),
        )
        assertTrue(decision(service, "https://ads.test/a.js") is DnrDecision.Allow)
        val stale = service.getDynamicRules(extension.id)
        assertTrue(stale is DnrServiceResult.Failure)
        assertEquals(DnrServiceError.STALE_INSTALLATION, (stale as DnrServiceResult.Failure).error)

        authority = null
        val unauthorized = service.getDynamicRules(extension.id)
        assertTrue(unauthorized is DnrServiceResult.Failure)
        assertEquals(DnrServiceError.UNAUTHORIZED, (unauthorized as DnrServiceResult.Failure).error)

        authority = newAuthority(extension).copy(
            installation = InstallationRef(extension.identity, extension.generation + 1),
        )
        val activation = service.activate(extension)
        assertTrue(activation is DnrServiceResult.Failure)
        assertEquals(DnrServiceError.STALE_INSTALLATION, (activation as DnrServiceResult.Failure).error)
    }

    @Test
    fun actionsThatNeedHostAccessAreRejectedWithoutIt() {
        val modifyHeaders =
            """{"id":1,"priority":1,"action":{"type":"modifyHeaders","requestHeaders":[{"header":"x-test","operation":"set","value":"1"}]},"condition":{"urlFilter":"||ads.test","resourceTypes":["script"]}}"""
        val extension = install(
            manifest(resources = listOf(Triple("base", true, "rules/base.json"))),
            "rules/base.json" to rules(modifyHeaders),
        )

        authority = newAuthority(extension, "declarativeNetRequest")
        assertTrue(service().activate(extension) is DnrServiceResult.Failure)

        authority = newAuthority(extension, "declarativeNetRequestWithHostAccess")
        val activation = service().activate(extension)
        assertTrue("$activation", activation is DnrServiceResult.Success)
    }

    @Test
    fun dynamicRulesPersistAcrossServiceInstancesAndRejectedUpdatesDoNotChangeThem() {
        val extension = install(manifest())
        authority = newAuthority(extension)
        val first = service()
        assertTrue(first.activate(extension) is DnrServiceResult.Success)

        val add = dynamicRules(blockRule(1, "||dyn.test"))
        val updated = first.updateDynamicRules(extension.id, emptySet(), add)
        assertTrue("$updated", updated is DnrServiceResult.Success)
        assertTrue(decision(first, "https://dyn.test/a.js") is DnrDecision.Block)

        val reloaded = service()
        assertTrue(reloaded.activate(extension) is DnrServiceResult.Success)
        val persisted = success(reloaded.getDynamicRules(extension.id))
        assertEquals(listOf(1), persisted.map { it.id })
        assertTrue(decision(reloaded, "https://dyn.test/a.js") is DnrDecision.Block)

        val invalid = dynamicRules("""{"id":9,"condition":{}}""")
        val rejected = reloaded.updateDynamicRules(extension.id, emptySet(), invalid)
        assertTrue(rejected is DnrServiceResult.Failure)
        assertEquals(DnrServiceError.INVALID_ARGUMENT, (rejected as DnrServiceResult.Failure).error)
        val stillThere = success(reloaded.getDynamicRules(extension.id))
        assertEquals(listOf(1), stillThere.map { it.id })
        val reloadedAgain = service()
        reloadedAgain.activate(extension)
        val persistedAgain = success(reloadedAgain.getDynamicRules(extension.id))
        assertEquals(listOf(1), persistedAgain.map { it.id })
    }

    @Test
    fun sessionRulesLiveOnlyInTheServiceInstance() {
        val extension = install(manifest())
        authority = newAuthority(extension)
        val first = service()
        first.activate(extension)
        assertTrue(
            first.updateSessionRules(extension.id, emptySet(), dynamicRules(blockRule(1, "||session.test"))) is
                DnrServiceResult.Success,
        )
        assertTrue(decision(first, "https://session.test/a.js") is DnrDecision.Block)

        val second = service()
        assertTrue(second.activate(extension) is DnrServiceResult.Success)
        val session = success(second.getSessionRules(extension.id))
        assertTrue(session.isEmpty())
        assertTrue(decision(second, "https://session.test/a.js") is DnrDecision.Allow)
    }

    @Test
    fun combinedDynamicAndSessionRuleLimitIsEnforced() {
        val extension = install(manifest())
        authority = newAuthority(extension)
        val service = service(DnrStaticLimits.DEFAULT.copy(maxDynamicAndSessionRules = 1))
        service.activate(extension)

        assertTrue(
            service.updateDynamicRules(extension.id, emptySet(), dynamicRules(blockRule(1, "||one.test"))) is
                DnrServiceResult.Success,
        )
        val rejected = service.updateSessionRules(
            extension.id,
            emptySet(),
            dynamicRules(blockRule(2, "||two.test")),
        )
        assertTrue(rejected is DnrServiceResult.Failure)
        assertEquals(DnrServiceError.LIMIT_EXCEEDED, (rejected as DnrServiceResult.Failure).error)
        val session = success(service.getSessionRules(extension.id))
        assertTrue(session.isEmpty())
    }

    @Test
    fun enabledRulesetsAndDisabledStaticRulesPersistAndAreFiltered() {
        val extension = install(
            manifest(
                resources = listOf(
                    Triple("base", true, "rules/base.json"),
                    Triple("extra", false, "rules/extra.json"),
                ),
            ),
            "rules/base.json" to rules(blockRule(1, "||base.test")),
            "rules/extra.json" to rules(blockRule(1, "||extra.test")),
        )
        authority = newAuthority(extension)
        val first = service()
        first.activate(extension)
        assertTrue(decision(first, "https://extra.test/a.js") is DnrDecision.Allow)

        val enabled = first.updateEnabledRulesets(extension, setOf("extra"), emptySet())
        assertTrue("$enabled", enabled is DnrServiceResult.Success)
        assertEquals(listOf("base", "extra"), success(enabled))
        assertTrue(decision(first, "https://extra.test/a.js") is DnrDecision.Block)

        assertTrue(
            first.updateStaticRules(extension.id, "extra", setOf(1), emptySet()) is DnrServiceResult.Success,
        )
        assertTrue(decision(first, "https://extra.test/a.js") is DnrDecision.Allow)
        val disabled = success(first.getDisabledRuleIds(extension.id, "extra"))
        assertEquals(listOf(1), disabled)

        val second = service()
        assertTrue(second.activate(extension) is DnrServiceResult.Success)
        val persistedEnabled = success(second.getEnabledRulesets(extension.id))
        assertEquals(listOf("base", "extra"), persistedEnabled)
        val persistedDisabled = success(second.getDisabledRuleIds(extension.id, "extra"))
        assertEquals(listOf(1), persistedDisabled)
        assertTrue(decision(second, "https://extra.test/a.js") is DnrDecision.Allow)
        assertTrue(decision(second, "https://base.test/a.js") is DnrDecision.Block)
    }

    @Test
    fun oversizedStaticRulesetIsRejectedBeforeItIsParsed() {
        val extension = install(
            manifest(resources = listOf(Triple("base", true, "rules/base.json"))),
            "rules/base.json" to rules(blockRule(1, "||ads.test"), blockRule(2, "||tracker.test")),
        )
        authority = newAuthority(extension)
        val service = service(DnrStaticLimits.DEFAULT.copy(maxRulesetBytes = 64))
        val activation = service.activate(extension)
        assertTrue(activation is DnrServiceResult.Failure)
        assertEquals(DnrServiceError.INVALID_ARGUMENT, (activation as DnrServiceResult.Failure).error)
        assertTrue(activation.issues.any { it.code == DnrIssueCode.LIMIT_EXCEEDED })
    }

    @Test
    fun corruptPersistedDynamicStateFailsClosed() {
        val extension = install(manifest())
        authority = newAuthority(extension)
        assertTrue(service().activate(extension) is DnrServiceResult.Success)
        Files.write(persistenceRoot.resolve("dnr-${extension.id}.json"), "not json".toByteArray())

        val service = service()
        val activation = service.activate(extension)
        assertTrue(activation is DnrServiceResult.Failure)
        assertEquals(DnrServiceError.CORRUPT_STATE, (activation as DnrServiceResult.Failure).error)
        assertTrue(decision(service, "https://ads.test/a.js") is DnrDecision.Allow)
    }

    @Test
    fun streamsALargeStaticRulesetFromTheSnapshot() {
        val count = 2_000
        val content = buildString {
            append('[')
            for (id in 1..count) {
                if (id > 1) append(',')
                append(blockRule(id, "||site$id.test"))
            }
            append(']')
        }
        val extension = install(
            manifest(resources = listOf(Triple("base", true, "rules/base.json"))),
            "rules/base.json" to content,
        )
        authority = newAuthority(extension)
        val service = service()
        val activation = service.activate(extension)
        assertTrue("$activation", activation is DnrServiceResult.Success)
        assertEquals(count, success(activation).staticRuleCount)
        assertTrue(decision(service, "https://site1999.test/a.js") is DnrDecision.Block)
        assertFalse(decision(service, "https://other.test/a.js") is DnrDecision.Block)
    }
}
