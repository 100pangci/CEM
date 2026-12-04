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
import kotlinx.serialization.json.jsonArray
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
        val bridge = RuntimeExecutionBridge(runtime) { _ -> profile }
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

            val phase = bridge.phase(identity.session, identity.profile, identity.frame, identity.document, RunAt.DOCUMENT_IDLE.wireName)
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
            val keys = bridge.dispatch(batch.endpoint, context, """{"method":"storage.local.getKeys","args":[]}""")
            assertEquals("[\"visits\"]", Json.parseToJsonElement(keys.wire).jsonObject["value"].toString())
            val missing = bridge.dispatch(batch.endpoint, context, """{"method":"storage.sync.get","args":[]}""")
            assertEquals("API_UNAVAILABLE", Json.parseToJsonElement(missing.wire).jsonObject["error"]?.jsonPrimitive?.content)

            runtime.setEnabled(extension.id, false)
            val stale = bridge.dispatch(
                batch.endpoint,
                context,
                """{"method":"storage.local.get","args":[]}""",
            )
            assertEquals("INVALID_CONTEXT", Json.parseToJsonElement(stale.wire).jsonObject["error"]?.jsonPrimitive?.content)
            bridge.closeDocument(identity.session, identity.profile, identity.frame, identity.document)
            assertFalse(bridge.bind(batch.endpoint, UUID.randomUUID().toString()))
        } finally {
            bridge.close()
            runtime.close()
        }
    }

    @Test
    fun multipleTimingPhasesReuseOneEndpointAndExecutionContext() {
        val runtime = newRuntime()
        val bridge = RuntimeExecutionBridge(runtime) { _ -> profile }
        try {
            val manifest = """
                {
                  "manifest_version": 3,
                  "name": "two-phase",
                  "version": "1.0",
                  "content_scripts": [
                    {"matches": ["http://localhost/*"], "js": ["start.js"], "run_at": "document_start"},
                    {"matches": ["http://localhost/*"], "js": ["idle.js"], "run_at": "document_idle"}
                  ]
                }
            """.trimIndent().toByteArray()
            runtime.installZip(
                zip(
                    mapOf(
                        "manifest.json" to manifest,
                        "start.js" to "globalThis.started = true;".toByteArray(),
                        "idle.js" to "globalThis.idled = true;".toByteArray(),
                    ),
                ).inputStream(),
            ).also { runtime.setEnabled(it.id, true) }
            val id = newIdentity()
            bridge.openDocument(id.session, id.profile, id.frame, id.document, "http://localhost/first.html", true, false)

            val start = bridge.phase(id.session, id.profile, id.frame, id.document, RunAt.DOCUMENT_START.wireName).batches.single()
            assertTrue(bridge.bind(start.endpoint, "11111111-1111-4111-8111-111111111111"))
            val idle = bridge.phase(id.session, id.profile, id.frame, id.document, RunAt.DOCUMENT_IDLE.wireName).batches.single()

            assertEquals(start.endpoint, idle.endpoint)
            assertTrue(bridge.bind(idle.endpoint, "11111111-1111-4111-8111-111111111111"))
        } finally {
            bridge.close()
            runtime.close()
        }
    }

    @Test
    fun profileScopedDocumentsDoNotCloseOrShareStorageWithEachOther() {
        val runtime = newRuntime()
        val stablePartitions = mutableMapOf<String, UUID>()
        val bridge = RuntimeExecutionBridge(runtime) { key -> stablePartitions.getOrPut(key.value) { UUID.randomUUID() } }
        try {
            val extension = runtime.installZip(fixtureZip(), setOf("storage"))
            runtime.setEnabled(extension.id, true)
            val first = newIdentity()
            val secondProfile = UUID.randomUUID().toString()
            bridge.openDocument(first.session, first.profile, first.frame, first.document, "http://localhost/first.html", true, false)
            bridge.openDocument(first.session, secondProfile, first.frame, first.document, "http://localhost/first.html", true, false)

            val firstEndpoint = bridge.phase(first.session, first.profile, first.frame, first.document, RunAt.DOCUMENT_IDLE.wireName).batches.single().endpoint
            val secondEndpoint = bridge.phase(first.session, secondProfile, first.frame, first.document, RunAt.DOCUMENT_IDLE.wireName).batches.single().endpoint
            assertFalse(firstEndpoint == secondEndpoint)
            val firstContext = "11111111-1111-4111-8111-111111111111"
            val secondContext = "22222222-2222-4222-8222-222222222222"
            assertTrue(bridge.bind(firstEndpoint, firstContext))
            assertTrue(bridge.bind(secondEndpoint, secondContext))
            bridge.dispatch(firstEndpoint, firstContext, """{"method":"storage.local.set","args":[{"scope":"first"}]}""")

            val isolatedRead = bridge.dispatch(secondEndpoint, secondContext, """{"method":"storage.local.get","args":["scope"]}""")
            assertEquals("{}", Json.parseToJsonElement(isolatedRead.wire).jsonObject["value"].toString())
            bridge.closeDocument(first.session, first.profile, first.frame, first.document)
            val stillOpen = bridge.dispatch(secondEndpoint, secondContext, """{"method":"storage.local.get","args":[]}""")
            assertEquals("{}", Json.parseToJsonElement(stillOpen.wire).jsonObject["value"].toString())
        } finally {
            bridge.close()
            runtime.close()
        }
    }

    @Test
    fun privateProfilesAreRejectedAndSubframesAreAcceptedWhileNonWebDocumentsRemainRejected() {
        val runtime = newRuntime()
        val bridge = RuntimeExecutionBridge(runtime) { _ -> profile }
        try {
            val id = newIdentity()
            val privateFailure = org.junit.Assert.assertThrows(RuntimeExecutionFailure::class.java) {
                bridge.openDocument(id.session, id.profile, id.frame, id.document, "https://example.test/", true, true)
            }
            assertEquals("PROFILE_UNSUPPORTED", privateFailure.code)

            bridge.openDocument(id.session, id.profile, id.frame, id.document, "https://example.test/", false, false)
            assertTrue(bridge.phase(id.session, id.profile, id.frame, id.document, RunAt.DOCUMENT_IDLE.wireName).batches.isEmpty())
            bridge.closeDocument(id.session, id.profile, id.frame, id.document)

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
        val bridge = RuntimeExecutionBridge(runtime) { _ -> profile }
        try {
            val extension = runtime.installZip(fixtureZip(), setOf("storage"))
            runtime.setEnabled(extension.id, true)
            val id = newIdentity()
            bridge.openDocument(id.session, id.profile, id.frame, id.document, "http://localhost/first.html", true, false)
            val endpoint = bridge.phase(id.session, id.profile, id.frame, id.document, RunAt.DOCUMENT_IDLE.wireName).batches.single().endpoint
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

    @Test
    fun sameUrlInAnotherFrameAndAfterReloadDoesNotReuseAnEndpoint() {
        newRuntime().use { runtime ->
            RuntimeExecutionBridge(runtime) { profile }.use { bridge ->
                val extension = runtime.installZip(fixtureZip(), setOf("storage"))
                runtime.setEnabled(extension.id, true)
                val first = newIdentity()
                val other = first.copy(frame = UUID.randomUUID().toString(), document = UUID.randomUUID().toString())
                val reloaded = first.copy(document = UUID.randomUUID().toString())
                fun openEndpoint(id: Identity): String {
                    bridge.openDocument(id.session, id.profile, id.frame, id.document, "http://localhost/first.html", true, false)
                    return bridge.phase(id.session, id.profile, id.frame, id.document, RunAt.DOCUMENT_IDLE.wireName)
                        .batches.single().endpoint
                }
                val firstEndpoint = openEndpoint(first)
                val otherEndpoint = openEndpoint(other)
                val oldContext = UUID.randomUUID().toString()
                val otherContext = UUID.randomUUID().toString()
                assertTrue(bridge.bind(firstEndpoint, oldContext))
                assertTrue(bridge.bind(otherEndpoint, otherContext))

                val reloadedEndpoint = openEndpoint(reloaded)
                assertEquals(3, setOf(firstEndpoint, otherEndpoint, reloadedEndpoint).size)
                val request = """{"method":"storage.local.get","args":[]}"""
                val old = org.junit.Assert.assertThrows(RuntimeExecutionFailure::class.java) {
                    bridge.dispatch(firstEndpoint, oldContext, request)
                }
                assertEquals("ENDPOINT_UNKNOWN", old.code)
                assertEquals("{}", Json.parseToJsonElement(bridge.dispatch(otherEndpoint, otherContext, request).wire)
                    .jsonObject["value"].toString())
                val newContext = UUID.randomUUID().toString()
                assertTrue(bridge.bind(reloadedEndpoint, newContext))
                assertEquals("{}", Json.parseToJsonElement(bridge.dispatch(reloadedEndpoint, newContext, request).wire)
                    .jsonObject["value"].toString())
            }
        }
    }

    @Test
    fun bridgeRelaysMessagesPortsAndRuntimeEventsThroughOpaqueHandles() {
        val runtime = newRuntime()
        val bridge = RuntimeExecutionBridge(runtime) { _ -> profile }
        try {
            val extension = runtime.installZip(fixtureZip(), setOf("storage"))
            runtime.setEnabled(extension.id, true)
            val first = newIdentity()
            val second = Identity(
                first.session,
                first.profile,
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
            )
            bridge.openDocument(first.session, first.profile, first.frame, first.document, "http://localhost/first.html", true, false)
            bridge.openDocument(second.session, second.profile, second.frame, second.document, "http://localhost/second.html", true, false)
            val firstPhase = bridge.phase(first.session, first.profile, first.frame, first.document, RunAt.DOCUMENT_IDLE.wireName)
            val secondPhase = bridge.phase(second.session, second.profile, second.frame, second.document, RunAt.DOCUMENT_IDLE.wireName)
            val firstEndpoint = firstPhase.batches.single().endpoint
            val secondEndpoint = secondPhase.batches.single().endpoint
            assertTrue("storage.local.get" in firstPhase.batches.single().registeredMethods)
            assertTrue("runtime.onMessage" in firstPhase.batches.single().deliveredEvents)
            val firstContext = UUID.randomUUID().toString()
            val secondContext = UUID.randomUUID().toString()
            assertTrue(bridge.bind(firstEndpoint, firstContext))
            assertTrue(bridge.bind(secondEndpoint, secondContext))

            assertTrue(bridge.listenForMessages(firstEndpoint, firstContext, true))
            assertTrue(bridge.listenForMessages(secondEndpoint, secondContext, true))
            val queued = bridge.sendMessage(firstEndpoint, firstContext, """{"hello":true}""")
                as ExecutionMessageSend.Queued
            assertTrue(bridge.drainEvents(firstEndpoint, firstContext).isEmpty())
            val incoming = bridge.drainEvents(secondEndpoint, secondContext).single()
            assertEquals("runtime.onMessage", incoming.name)
            assertEquals(secondEndpoint, incoming.endpoint)
            val incomingArgs = Json.parseToJsonElement(incoming.arguments).jsonArray
            assertEquals("""{"hello":true}""", incomingArgs[0].toString())
            assertEquals(queued.requestToken, incomingArgs[2].jsonPrimitive.content)

            assertTrue(bridge.respondToMessage(secondEndpoint, secondContext, queued.requestToken, """{"ok":true}"""))
            val response = bridge.drainEvents(firstEndpoint, firstContext).single()
            assertEquals("runtime.onMessageResponse", response.name)
            val responseArgs = Json.parseToJsonElement(response.arguments).jsonArray
            assertEquals(queued.requestToken, responseArgs[0].jsonPrimitive.content)
            assertEquals("""{"ok":true}""", responseArgs[1].toString())

            assertTrue(bridge.listenForPorts(secondEndpoint, secondContext, true))
            val port = bridge.connectPort(firstEndpoint, firstContext, secondEndpoint, "sync") as ExecutionPortOpen.Opened
            val connected = bridge.drainEvents(secondEndpoint, secondContext).single()
            assertEquals("runtime.onConnect", connected.name)
            assertEquals(port.portToken, Json.parseToJsonElement(connected.arguments).jsonArray[0].jsonPrimitive.content)
            assertTrue(bridge.postPortMessage(firstEndpoint, firstContext, port.portToken, """{"n":2}"""))
            val portMessage = bridge.drainEvents(secondEndpoint, secondContext).single()
            assertEquals("runtime.onPortMessage", portMessage.name)
            assertTrue(bridge.disconnectPort(firstEndpoint, firstContext, port.portToken))
            assertEquals("runtime.onPortDisconnect", bridge.drainEvents(secondEndpoint, secondContext).single().name)

            // No verified worker backend is configured in production; a host event must not
            // fabricate a running worker or an accepted delivery.
            assertEquals("NOT_REGISTERED", bridge.backgroundEvent(extension.id, first.profile, "wake", "{}"))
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
