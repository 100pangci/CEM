package dev.cem.runtime

import dev.cem.contract.CapabilityRegistry
import dev.cem.contract.DocumentKey
import dev.cem.contract.FrameKey
import dev.cem.contract.ProfileKey
import dev.cem.contract.TransportSessionId
import dev.cem.contract.World
import dev.cem.network.dnr.DnrExtensionService
import dev.cem.network.dnr.DnrPersistence
import dev.cem.runtime.api.JavaScriptApiSurface
import dev.cem.runtime.api.RuntimeApiModule
import dev.cem.runtime.api.generated.GeneratedApiCatalog
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.manifest.RunAt
import dev.cem.runtime.scripting.UserScriptsPersistence
import dev.cem.runtime.scripting.UserScriptsRegistry
import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.storage.StorageService
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompatibilityReportTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun generateCompatibilityReportForRegisteredRuntimeRoutes() {
        val storage = LocalStorage(temporary.newFolder("storage").toPath())
        val userScripts = UserScriptsRegistry(
            UserScriptsPersistence(Files.createDirectories(temporary.newFolder("user-scripts").toPath())),
            access = { null },
        )
        // Enumerate the production DNR routes, not browser interception. The fixture below
        // only reports methods it actually calls successfully from its content-script context.
        val dnr = DnrExtensionService(DnrPersistence(temporary.newFolder("dnr").toPath()), access = { null })
        val apis = RuntimeApiModule(StorageService(storage), userScripts = userScripts, dnr = dnr)
        val (methods, fixtureVerified) = ExtensionRuntime(
            InstallationStore(temporary.newFolder("installations").toPath()),
            storage,
            verifiedTimings = setOf(RunAt.DOCUMENT_IDLE),
            apis = apis,
        ).use { it.registeredApiMethods() to verifyPlatformRoutes(it) }
        val internalRoutes = methods.filter { it.startsWith("cem.") }.sorted()
        val registrations = (methods - internalRoutes.toSet()).groupBy(JavaScriptApiSurface::schemaName)
        val upstream = GeneratedApiCatalog
        val unknownMethods = registrations.keys - upstream.methods.keys
        assertTrue("Runtime routes without an upstream declaration: $unknownMethods", unknownMethods.isEmpty())

        val report = buildJsonObject {
            put("schema", "cem.compatibility/2")
            put("chromiumRevision", upstream.SCHEMA_REVISION)
            put("apiScope", "RUNTIME_DISPATCHER")
            put("fixtureScope", "Direct Runtime dispatch through a bound CEM content-script context; no Android or Chrome")
            putJsonObject("methodCounts") {
                put("schemaMethods", upstream.methods.size)
                put("schemaMethodsWithHandlers", registrations.size)
                put("registeredWireHandlers", methods.size - internalRoutes.size)
                put("independentTests", "SEE_JUNIT_REPORT")
                put("platformFixtureVerifiedWireHandlers", fixtureVerified.size)
                put("androidHostVerifiedWireHandlers", 0)
                put("chromeVerifiedWireHandlers", 0)
            }
            putJsonArray("internalWireHandlers") { internalRoutes.forEach { add(it) } }
            putJsonObject("capabilities") {
                CapabilityRegistry.localPlatform.snapshot().forEach { (capability, record) ->
                    putJsonObject(capability.name) {
                        put("implementation", record.implementation.name)
                        put("host", record.host.name)
                    }
                }
            }
            putJsonObject("apiMethods") {
                upstream.methods.keys.sorted().forEach { method ->
                    putJsonObject(method) {
                        val routes = registrations[method].orEmpty()
                        put("dispatcher", if (routes.isEmpty()) "NOT_REGISTERED" else "REGISTERED")
                        putJsonArray("wireMethods") { routes.sorted().forEach { add(it) } }
                        putJsonArray("platformFixtureVerified") { routes.filter(fixtureVerified::contains).sorted().forEach { add(it) } }
                        put("androidHost", "NOT_VERIFIED")
                        put("chromeDevice", "NOT_VERIFIED")
                    }
                }
            }
            put("samples", sampleReport(registrations.keys))
        }
        System.getProperty("cem.compatibilityReport")?.let { configured ->
            val output = Path.of(configured)
            Files.createDirectories(output.parent)
            val json = Json { prettyPrint = true }
            output.toFile().writeText(json.encodeToString(JsonObject.serializer(), report) + "\n")
        }
    }

    private fun verifyPlatformRoutes(runtime: ExtensionRuntime): Set<String> {
        val installed = runtime.installZip(ByteArrayInputStream(fixtureZip()), setOf("storage"))
        runtime.setEnabled(installed.id, true)
        val session = TransportSessionId("report")
        val profile = ProfileKey("report")
        val frame = FrameKey("report")
        val document = DocumentKey("report")
        val observed = DocumentObservation(session, profile, frame, document, UUID.randomUUID(), "https://example.invalid/", true)
        val handle = checkNotNull(runtime.openDocument(observed))
        val endpoint = runtime.phase(handle, RunAt.DOCUMENT_IDLE).batches.single().endpoint
        val context = RuntimeContext(session, profile, frame, document, UUID.randomUUID())
        assertTrue(runtime.bind(endpoint, context, World.ISOLATED))
        val verified = linkedSetOf<String>()
        fun expect(method: String, args: String, expected: JsonElement) {
            val reply = runtime.dispatch(endpoint, context, World.ISOLATED, """{"method":"$method","args":$args}""")
            assertEquals(method, expected, reply.wire["value"])
            verified += method
        }
        expect("storage.local.set", """[{"status":"ready"}]""", JsonNull)
        expect("storage.local.get", "[]", buildJsonObject { put("status", "ready") })
        expect("storage.local.getKeys", "[]", JsonArray(listOf(JsonPrimitive("status"))))
        expect("storage.local.getBytesInUse", "[]", JsonPrimitive(13)) // key (6) + JSON string including quotes (7)
        expect("storage.local.remove", """["status"]""", JsonNull)
        expect("storage.local.get", "[]", JsonObject(emptyMap()))
        expect("storage.local.set", """[{"clearMe":true}]""", JsonNull)
        expect("storage.local.clear", "[]", JsonNull)
        expect("storage.local.get", "[]", JsonObject(emptyMap()))
        return verified
    }

    private fun fixtureZip(): ByteArray = ByteArrayOutputStream().also { result ->
        ZipOutputStream(result).use { zip ->
            mapOf(
                "manifest.json" to """{"name":"Compatibility fixture","version":"1","manifest_version":3,"permissions":["storage"],"content_scripts":[{"matches":["https://example.invalid/*"],"js":["test.js"]}]}""",
                "test.js" to "// No browser or JS execution is claimed by this API test.",
            ).forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.encodeToByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun sampleReport(implemented: Set<String>): JsonObject {
        val baseline = Path.of(System.getProperty("cem.repoRoot"), "docs", "evidence", "phase30-sample-inventory.json")
        val samples = Json.parseToJsonElement(baseline.toFile().readText()).jsonObject.getValue("samples").jsonObject
        return buildJsonObject {
            for ((name, value) in samples) {
                val sample = value.jsonObject
                putJsonObject(name) {
                    put("version", sample.getValue("version"))
                    put("sha256", sample.getValue("sha256"))
                    put("installation", "PHASE_3_0_VERIFIED")
                    put("installationEvidence", "docs/evidence/phase30-extension-baseline.md")
                    put("manifest", "INSTALL_COMPATIBILITY_PARSED")
                    put("permissions", "DECLARED_BY_SAMPLE_NOT_RUNTIME_GRANTS")
                    put("declaredPermissions", sample.getValue("declared_permissions"))
                    put("declaredHostPermissions", sample.getValue("declared_host_permissions"))
                    val declared = (sample.getValue("declared_permissions") as JsonArray).map { (it as JsonPrimitive).content }
                    putJsonArray("declaredPermissionNamespacesWithoutRegisteredHandlers") {
                        val namespaces = GeneratedApiCatalog.namespaces.keys
                        declared.filter { it in namespaces && implemented.none { method -> method.startsWith("$it.") } }
                            .forEach { add(it) }
                    }
                    put("apiExecution", "NOT_TESTED")
                    put("declaredWorker", sample.getValue("declared_worker"))
                    put("worker", "NOT_TESTED")
                    put("declaredPopup", sample.getValue("declared_popup"))
                    put("declaredOptions", sample.getValue("declared_options"))
                    put("pages", "NOT_TESTED")
                    put("contentScriptCount", sample.getValue("content_script_count"))
                    put("contentScripts", "NOT_TESTED")
                    put("dnrRulesetCount", sample.getValue("ruleset_count"))
                    put("dnrRequestEnforcement", "HOST_UNAVAILABLE")
                    put("chromeExecution", "NOT_TESTED")
                    put("productionBlocker", "No verified Chrome production execution authority for third-party extensions")
                }
            }
        }
    }
}
