package dev.cem.runtime.scripting

import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.InstallationRef
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UserScriptsRegistryTest {
    @Rule
    @JvmField
    val temporary = TemporaryFolder()

    private lateinit var root: Path
    private var access: UserScriptsAccess? = null
    private val extensionId = "extension-a"

    @Before
    fun setUp() {
        root = temporary.newFolder("user-scripts").toPath()
        access = authorized(generation = 1)
    }

    private fun authorized(
        generation: Long = 1,
        permissions: Set<String> = setOf("userScripts"),
        enabled: Boolean = true,
    ): UserScriptsAccess = UserScriptsAccess(
        installation = InstallationRef(ExtensionInstallation(extensionId, "installation-1"), generation),
        enabled = enabled,
        apiPermissions = permissions,
    )

    private fun registry(limits: UserScriptsLimits = UserScriptsLimits.DEFAULT): UserScriptsRegistry =
        UserScriptsRegistry(UserScriptsPersistence(root, limits), { access }, limits)

    private fun scriptObject(
        id: String? = "script-1",
        code: String? = "console.log('cem');",
        file: String? = null,
        matches: List<String> = listOf("*://*/*"),
        extra: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = buildJsonObject {
        id?.let { put("id", it) }
        put("matches", buildJsonArray { matches.forEach { add(JsonPrimitive(it)) } })
        put(
            "js",
            buildJsonArray {
                add(
                    buildJsonObject {
                        code?.let { put("code", it) }
                        file?.let { put("file", it) }
                    },
                )
            },
        )
        extra()
    }

    private fun array(vararg elements: JsonElement): JsonArray = JsonArray(elements.toList())

    private fun <T> failure(result: UserScriptsResult<T>): UserScriptsResult.Failure {
        assertTrue("expected failure but was $result", result is UserScriptsResult.Failure)
        return result as UserScriptsResult.Failure
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> success(result: UserScriptsResult<T>): T {
        assertTrue("expected success but was $result", result is UserScriptsResult.Success)
        return (result as UserScriptsResult.Success<T>).value
    }

    @Test
    fun registeredScriptsSurviveAProcessRestart() {
        val first = registry()
        val registered = first.register(extensionId, array(scriptObject()))
        assertTrue("$registered", registered is UserScriptsResult.Success)
        assertEquals("script-1", success(registered).single().id)

        val reopened = registry()
        val scripts = success(reopened.getScripts(extensionId))
        assertEquals(1, scripts.size)
        assertEquals("console.log('cem');", scripts.single().js.single().code)
        assertEquals(listOf("*://*/*"), scripts.single().matches)
    }

    @Test
    fun missingIdIsGeneratedAndPersisted() {
        val first = registry()
        val registered = success(first.register(extensionId, array(scriptObject(id = null))))
        val generated = registered.single().id
        assertTrue(generated.isNotBlank())

        val reopened = registry()
        val scripts = success(reopened.getScripts(extensionId))
        assertEquals(generated, scripts.single().id)
    }

    @Test
    fun updateReplacesOnlyExistingScriptsAndPersists() {
        val first = registry()
        first.register(extensionId, array(scriptObject(code = "one();")))
        val updated = first.update(extensionId, array(scriptObject(code = "two();")))
        assertTrue("$updated", updated is UserScriptsResult.Success)
        assertEquals("two();", success(updated).single().js.single().code)

        val reopened = registry()
        val scripts = success(reopened.getScripts(extensionId))
        assertEquals("two();", scripts.single().js.single().code)

        val unknown = reopened.update(extensionId, array(scriptObject(id = "missing")))
        assertEquals(UserScriptsError.NOT_FOUND, failure(unknown).error)
        val unchanged = success(reopened.getScripts(extensionId))
        assertEquals("two();", unchanged.single().js.single().code)
    }

    @Test
    fun unregisterFiltersByIdsAndClearsAll() {
        val first = registry()
        first.register(
            extensionId,
            array(scriptObject(id = "one"), scriptObject(id = "two")),
        )
        assertTrue(first.unregister(extensionId, setOf("one")) is UserScriptsResult.Success)
        val remaining = success(first.getScripts(extensionId))
        assertEquals(listOf("two"), remaining.map { it.id })

        assertTrue(first.unregister(extensionId) is UserScriptsResult.Success)
        assertTrue(success(registry().getScripts(extensionId)).isEmpty())
    }

    @Test
    fun everyOperationRequiresLiveUserScriptsPermission() {
        registry().register(extensionId, array(scriptObject()))

        access = null
        assertEquals(UserScriptsError.UNAUTHORIZED, failure(registry().getScripts(extensionId)).error)

        access = authorized(permissions = emptySet())
        assertEquals(UserScriptsError.PERMISSION_DENIED, failure(registry().getScripts(extensionId)).error)

        access = authorized(enabled = false)
        assertEquals(UserScriptsError.PERMISSION_DENIED, failure(registry().getScripts(extensionId)).error)

        access = authorized(generation = 2)
        val afterUpdate = registry().getScripts(extensionId)
        assertTrue("$afterUpdate", afterUpdate is UserScriptsResult.Success)
        assertEquals(1, success(afterUpdate).size)
    }

    @Test
    fun validationRejectsUnknownFieldsAndUnsupportedShapes() {
        val registry = registry()
        assertEquals(
            UserScriptsError.INVALID_ARGUMENT,
            failure(registry.register(extensionId, array(scriptObject { put("css", JsonPrimitive("x")) }))).error,
        )
        assertEquals(
            UserScriptsError.INVALID_ARGUMENT,
            failure(
                registry.register(
                    extensionId,
                    array(buildJsonObject { put("id", "x"); put("js", buildJsonArray { }) }),
                ),
            ).error,
        )
        assertEquals(
            UserScriptsError.INVALID_ARGUMENT,
            failure(registry.register(extensionId, array(scriptObject(code = "x", file = "x.js")))).error,
        )
        assertEquals(
            UserScriptsError.INVALID_ARGUMENT,
            failure(registry.register(extensionId, array(scriptObject(matches = listOf("not a pattern"))))).error,
        )
        assertEquals(
            UserScriptsError.INVALID_ARGUMENT,
            failure(
                registry.register(
                    extensionId,
                    array(scriptObject { put("world", JsonPrimitive("MAIN")); put("worldId", JsonPrimitive("x")) }),
                ),
            ).error,
        )
        assertEquals(
            UserScriptsError.INVALID_ARGUMENT,
            failure(registry.register(extensionId, array(scriptObject(code = null, file = "../escape.js")))).error,
        )
        assertTrue(registry.register(extensionId, array(scriptObject(code = null, file = "content.js"))) is UserScriptsResult.Success)
    }

    @Test
    fun duplicateIdsAreRejectedWithinAndAcrossCalls() {
        val registry = registry()
        assertTrue(
            registry.register(extensionId, array(scriptObject(id = "one"))) is UserScriptsResult.Success,
        )
        assertEquals(
            UserScriptsError.DUPLICATE_ID,
            failure(registry.register(extensionId, array(scriptObject(id = "one")))).error,
        )

        val sameBatch = registry.register(
            extensionId,
            array(scriptObject(id = "two"), scriptObject(id = "two")),
        )
        assertEquals(UserScriptsError.DUPLICATE_ID, failure(sameBatch).error)
    }

    @Test
    fun scriptCountLimitIsEnforcedBeforeParsing() {
        val registry = registry(UserScriptsLimits.DEFAULT.copy(maxScriptsPerExtension = 1))
        assertTrue(registry.register(extensionId, array(scriptObject(id = "one"))) is UserScriptsResult.Success)
        val rejected = registry.register(extensionId, array(scriptObject(id = "two")))
        assertEquals(UserScriptsError.LIMIT_EXCEEDED, failure(rejected).error)
    }

    @Test
    fun worldConfigurationsPersistAndReset() {
        val first = registry()
        val properties = buildJsonObject {
            put("worldId", "custom")
            put("csp", "script-src 'self'")
            put("messaging", true)
        }
        val configured = first.configureWorld(extensionId, properties)
        assertTrue("$configured", configured is UserScriptsResult.Success)
        assertEquals(
            UserScriptWorldConfiguration("custom", "script-src 'self'", true),
            success(configured),
        )

        val reopened = registry()
        val worlds = success(reopened.getWorldConfigurations(extensionId))
        assertEquals(listOf("custom"), worlds.map { it.worldId })

        assertTrue(reopened.resetWorldConfiguration(extensionId, "custom") is UserScriptsResult.Success)
        assertTrue(
            success(registry().getWorldConfigurations(extensionId)).isEmpty(),
        )

        val defaultWorld = buildJsonObject { put("messaging", false) }
        assertTrue(reopened.configureWorld(extensionId, defaultWorld) is UserScriptsResult.Success)
        assertTrue(reopened.resetWorldConfiguration(extensionId) is UserScriptsResult.Success)
        assertTrue(
            success(registry().getWorldConfigurations(extensionId)).isEmpty(),
        )
    }

    @Test
    fun corruptPersistedStateFailsClosed() {
        Files.write(root.resolve("user-scripts-$extensionId.json"), "{broken".toByteArray())
        val result = registry().getScripts(extensionId)
        assertEquals(UserScriptsError.CORRUPT_STATE, failure(result).error)
    }

    @Test
    fun purgeDeletesPersistedState() {
        val first = registry()
        first.register(extensionId, array(scriptObject()))
        assertTrue(Files.exists(root.resolve("user-scripts-$extensionId.json")))
        assertTrue(first.purge(extensionId) is UserScriptsResult.Success)
        assertFalse(Files.exists(root.resolve("user-scripts-$extensionId.json")))
        assertTrue(success(registry().getScripts(extensionId)).isEmpty())
    }

    @Test
    fun getScriptsJsonReturnsRegisteredValues() {
        val registry = registry()
        registry.register(extensionId, array(scriptObject()))
        val json = registry.getScriptsJson(extensionId)
        assertTrue(json is UserScriptsResult.Success)
        val array = success(json)
        assertEquals(1, array.size)
        assertEquals("script-1", (array[0] as JsonObject)["id"]?.let { (it as JsonPrimitive).content })
    }
}
