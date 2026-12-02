package dev.cem.runtime

import dev.cem.contract.CapabilityRegistry
import dev.cem.runtime.api.generated.GeneratedApiCatalog
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.storage.LocalStorage
import java.nio.file.Files
import java.nio.file.Paths
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompatibilityReportTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun generateCompatibilityReportForRegisteredRuntimeRoutes() {
        val methods = ExtensionRuntime(
            InstallationStore(temporary.newFolder("installations").toPath()),
            LocalStorage(temporary.newFolder("storage").toPath()),
            verifiedTimings = emptySet(),
        ).use { it.registeredApiMethods() }
        val registrations = methods.groupBy { method ->
            if (method.startsWith("storage.local.")) {
                method.replaceFirst("storage.local.", "storage.StorageArea.")
            } else {
                method
            }
        }
        val upstream = GeneratedApiCatalog
        val unknownMethods = registrations.keys - upstream.methods.keys
        assertTrue("Runtime routes without an upstream declaration: $unknownMethods", unknownMethods.isEmpty())

        val report = buildJsonObject {
            put("schema", "cem.compatibility/1")
            put("chromiumRevision", upstream.SCHEMA_REVISION)
            put("apiScope", "RUNTIME_DISPATCHER")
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
                    }
                }
            }
        }
        val configured = System.getProperty("cem.compatibilityReport")
        if (configured != null) {
            val output = Paths.get(configured)
            Files.createDirectories(output.parent)
            val json = Json { prettyPrint = true }
            Files.write(output, (json.encodeToString(JsonObject.serializer(), report) + "\n").toByteArray())
        }
    }
}
