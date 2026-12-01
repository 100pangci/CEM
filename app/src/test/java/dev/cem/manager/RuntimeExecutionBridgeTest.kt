package dev.cem.manager

import dev.cem.runtime.ExtensionRuntime
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.manifest.RunAt
import dev.cem.runtime.storage.LocalStorage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeExecutionBridgeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val root: Path get() = temporary.root.toPath()
    private val profile = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")

    @Test
    fun matchingInstalledScriptStorageAndRevocationUseTheRealRuntime() {
        val store = InstallationStore(Files.createDirectories(root.resolve("registrations")))
        val runtime = ExtensionRuntime(
            store,
            LocalStorage(Files.createDirectories(root.resolve("storage"))),
            RunAt.entries.toSet(),
        )
        val bridge = RuntimeExecutionBridge(runtime) { profile }
        try {
            val extension = runtime.installZip(fixtureZip(), setOf("storage"))
            val enabledExtension = runtime.setEnabled(extension.id, true)
            val identity = newIdentity()
            bridge.openDocument(
                sessionValue = identity.session,
                profileValue = identity.profile,
                frameValue = identity.frame,
                documentValue = identity.document,
                url = "http://localhost/first.html",
                isMainFrame = true,
                offTheRecord = false,
            )

            val phase = bridge.phase(identity.session, identity.frame, identity.document, RunAt.DOCUMENT_IDLE.wireName)
            assertTrue(phase.unavailable.isEmpty())
            assertEquals(1, phase.batches.size)
            val batch = phase.batches.single()
            assertEquals(extension.id, batch.extensionId)
            assertEquals(extension.identity.installationId, batch.installationId)
            assertEquals(enabledExtension.generation, batch.generation)
            assertEquals("1.0", batch.version)
            assertTrue(batch.storageAllowed)
            assertEquals(listOf("content.js"), batch.scripts.map { it.path })
            assertTrue(batch.scripts.single().text.contains("data-cem-storage-id"))

            val context = UUID.randomUUID().toString()
            assertTrue(bridge.bind(batch.endpoint, context))
            val write = bridge.dispatch(
                batch.endpoint,
                context,
                """{"method":"storage.local.set","args":[{"visits":1}]}""",
            )
            assertEquals("null", Json.parseToJsonElement(write.wire).jsonObject["value"].toString())
            assertEquals(batch.endpoint, write.events.single().endpoint)
            assertEquals("storage.onChanged", write.events.single().name)

            runtime.setEnabled(extension.id, false)
            val stale = bridge.dispatch(
                batch.endpoint,
                context,
                """{"method":"storage.local.get","args":[]}""",
            )
            assertEquals("INVALID_CONTEXT", Json.parseToJsonElement(stale.wire).jsonObject["error"]?.jsonPrimitive?.content)
            bridge.closeDocument(identity.session, identity.frame, identity.document)
            assertFalse(bridge.bind(batch.endpoint, UUID.randomUUID().toString()))
        } finally {
            bridge.close()
            runtime.close()
        }
    }

    @Test
    fun privateSubframeAndNonWebDocumentsAreRejectedBeforeRuntimeScheduling() {
        val runtime = newRuntime()
        val bridge = RuntimeExecutionBridge(runtime) { profile }
        try {
            val id = newIdentity()
            val privateFailure = org.junit.Assert.assertThrows(RuntimeExecutionFailure::class.java) {
                bridge.openDocument(id.session, id.profile, id.frame, id.document, "https://example.test/", true, true)
            }
            assertEquals("PROFILE_UNSUPPORTED", privateFailure.code)

            val frameFailure = org.junit.Assert.assertThrows(RuntimeExecutionFailure::class.java) {
                bridge.openDocument(id.session, id.profile, id.frame, id.document, "https://example.test/", false, false)
            }
            assertEquals("FRAME_UNSUPPORTED", frameFailure.code)

            val urlFailure = org.junit.Assert.assertThrows(RuntimeExecutionFailure::class.java) {
                bridge.openDocument(id.session, id.profile, id.frame, id.document, "file:///tmp/test.html", true, false)
            }
            assertEquals("DOCUMENT_UNSUPPORTED", urlFailure.code)
        } finally {
            bridge.close()
            runtime.close()
        }
    }

    @Test
    fun closingTransportSessionRevokesEveryEndpoint() {
        val runtime = newRuntime()
        val bridge = RuntimeExecutionBridge(runtime) { profile }
        try {
            val extension = runtime.installZip(fixtureZip(), setOf("storage"))
            runtime.setEnabled(extension.id, true)
            val id = newIdentity()
            bridge.openDocument(id.session, id.profile, id.frame, id.document, "http://localhost/first.html", true, false)
            val endpoint = bridge.phase(id.session, id.frame, id.document, RunAt.DOCUMENT_IDLE.wireName).batches.single().endpoint
            assertTrue(bridge.bind(endpoint, UUID.randomUUID().toString()))

            bridge.closeSession(id.session)
            val failure = org.junit.Assert.assertThrows(RuntimeExecutionFailure::class.java) {
                bridge.dispatch(endpoint, UUID.randomUUID().toString(), "{}")
            }
            assertEquals("ENDPOINT_UNKNOWN", failure.code)
        } finally {
            bridge.close()
            runtime.close()
        }
    }

    private fun newRuntime() = ExtensionRuntime(
        InstallationStore(Files.createDirectories(root.resolve("registrations"))),
        LocalStorage(Files.createDirectories(root.resolve("storage"))),
        RunAt.entries.toSet(),
    )

    private fun fixtureZip(): ByteArrayInputStream = zip(mapOf(
        "manifest.json" to Files.readAllBytes(Path.of(System.getProperty("cem.repoRoot"), "tests/fixtures/extension-storage/manifest.json")),
        "content.js" to Files.readAllBytes(Path.of(System.getProperty("cem.repoRoot"), "tests/fixtures/extension-storage/content.js")),
    )).inputStream()

    private fun zip(entries: Map<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { archive ->
            entries.forEach { (path, bytes) ->
                archive.putNextEntry(ZipEntry(path))
                archive.write(bytes)
                archive.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun newIdentity() = Identity(
        session = UUID.randomUUID().toString(),
        profile = UUID.randomUUID().toString(),
        frame = UUID.randomUUID().toString(),
        document = UUID.randomUUID().toString(),
    )

    private data class Identity(val session: String, val profile: String, val frame: String, val document: String)
}
