package dev.cem.runtime

import dev.cem.bridge.rpc.DocumentKey
import dev.cem.bridge.rpc.FrameKey
import dev.cem.bridge.rpc.ProfileKey
import dev.cem.bridge.rpc.TransportSessionId
import dev.cem.bridge.rpc.World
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeFixtureTest {
    @get:Rule val temporary = TemporaryFolder()
    private val base: Path get() = temporary.root.toPath()
    private val root = Path.of(System.getProperty("cem.repoRoot"))
    private val partition = UUID.randomUUID()
    private val sourceContexts = mutableMapOf<RuntimeEndpoint, RuntimeContext>()

    private fun contextFor(observation: DocumentObservation) = RuntimeContext(
        observation.session, observation.profile, observation.frame, observation.document, UUID.randomUUID(),
    )

    private fun bind(runtime: ExtensionRuntime, endpoint: RuntimeEndpoint, observation: DocumentObservation) {
        val context = contextFor(observation)
        assertTrue(runtime.bind(endpoint, context, World.ISOLATED))
        sourceContexts[endpoint] = context
    }

    private fun call(runtime: ExtensionRuntime, endpoint: RuntimeEndpoint, world: World, wire: String): ApiReply =
        runtime.dispatch(endpoint, sourceContexts.getValue(endpoint), world, wire)

    @Test(timeout = 30_000L)
    fun installedFixturesExecuteAcrossRefreshAndFreshRuntimeWithoutChrome() {
        FixtureHost().use { host ->
            val storageId = newRuntime().use { runtime ->
                installFixture(runtime, "extension-a")
                installFixture(runtime, "extension-b")
                val extension = runtime.installZip(fixtureZip("extension-storage"), setOf("storage"))
                runtime.setEnabled(extension.identity.extensionId, true)
                val first = observation()
                val initial = runtime.openDocument(first)!!
                val start = runtime.phase(initial, RunAt.DOCUMENT_START).batches
                assertEquals(2, start.size)
                assertTrue(runtime.phase(initial, RunAt.DOCUMENT_START).batches.isEmpty())
                val idle = runtime.phase(initial, RunAt.DOCUMENT_IDLE).batches
                assertEquals(1, idle.size)
                assertFixture(host.run(runtime, first, start, idle), "1", extension.identity.extensionId)

                val refreshedObservation = first.copy(document = DocumentKey("refresh"))
                val refreshed = runtime.openDocument(refreshedObservation)!!
                assertFalse(runtime.isLive(idle.single().endpoint))
                assertFixture(host.run(runtime, refreshedObservation, runtime.phase(refreshed, RunAt.DOCUMENT_START).batches,
                    runtime.phase(refreshed, RunAt.DOCUMENT_IDLE).batches), "2", extension.identity.extensionId)
                extension.identity.extensionId
            }
            newRuntime().use { restored ->
                val freshProcess = observation(session = "restarted-browser")
                val document = restored.openDocument(freshProcess)!!
                val start = restored.phase(document, RunAt.DOCUMENT_START).batches
                val idle = restored.phase(document, RunAt.DOCUMENT_IDLE).batches
                assertFixture(host.run(restored, freshProcess, start, idle), "3", storageId)
                val endpoint = idle.single().endpoint
                assertEquals("INVALID_CONTEXT", call(restored, endpoint, World.MAIN, getRequest).wire.error)
                assertEquals("PERMISSION_DENIED", call(restored, start.first().endpoint, World.ISOLATED, getRequest).wire.error)
                restored.setEnabled(storageId, false)
                assertEquals("INVALID_CONTEXT", call(restored, endpoint, World.ISOLATED, getRequest).wire.error)
                val next = restored.openDocument(freshProcess.copy(document = DocumentKey("after-disable")))!!
                assertTrue(restored.phase(next, RunAt.DOCUMENT_IDLE).batches.isEmpty())
                restored.uninstall(storageId)
            }
            assertEquals(2, InstallationStore(base.resolve("registrations")).list().size)
            assertTrue(LocalStorage(base.resolve("data")).get(dev.cem.runtime.storage.StoragePartition(partition, storageId)).isEmpty())
        }
    }

    @Test
    fun stagesCannotBeBackfilledAndFrameAndUrlAreEvaluatedFromHostObservations() {
        newRuntime(setOf(RunAt.DOCUMENT_IDLE)).use { runtime ->
            installFixture(runtime, "extension-a")
            val document = runtime.openDocument(observation(isMainFrame = false))!!
            assertEquals(1, runtime.phase(document, RunAt.DOCUMENT_START).unavailable.size)
            assertTrue(runtime.phase(document, RunAt.DOCUMENT_IDLE).batches.isEmpty())
            assertTrue(runtime.phase(document, RunAt.DOCUMENT_START).unavailable.isEmpty())
            val excluded = runtime.openDocument(observation(url = "https://example.invalid/", session = "other"))!!
            assertTrue(runtime.phase(excluded, RunAt.DOCUMENT_START).unavailable.isEmpty())
            val private = observation().let { it.copy(profile = ProfileKey("otr", incognito = true)) }
            assertNull(runtime.openDocument(private))
        }
    }

    @Test
    fun disjointInstallationsAndProfilePartitionsAndEvents() {
        newRuntime().use { runtime ->
            listOf("A", "B").forEach { name ->
                val extension = runtime.installZip(syntheticZip(name), setOf("storage"))
                runtime.setEnabled(extension.identity.extensionId, true)
            }
            val doc = runtime.openDocument(observation())!!
            val first = runtime.phase(doc, RunAt.DOCUMENT_IDLE).batches
            val a = first[0].endpoint
            val b = first[1].endpoint
            assertNotEquals(runtime.metadata(a)!!.id, runtime.metadata(b)!!.id)
            assertEquals(listOf("one.js", "two.js"), first[0].files.map { it.path })
            val secondObservation = observation(session = "second").copy(
                profile = ProfileKey("another"), stableProfileId = UUID.randomUUID(),
            )
            val secondDoc = runtime.openDocument(secondObservation)!!
            val second = runtime.phase(secondDoc, RunAt.DOCUMENT_IDLE).batches
                .single { runtime.metadata(it.endpoint)?.id == runtime.metadata(a)?.id }.endpoint

            val primary = observation()
            val unverified = contextFor(primary)
            assertEquals("INVALID_CONTEXT", runtime.dispatch(a, unverified, World.ISOLATED, getRequest).wire.error)
            assertFalse(runtime.bind(a, unverified, World.MAIN))
            assertFalse(runtime.bind(a, unverified.copy(document = DocumentKey("unrelated")), World.ISOLATED))
            bind(runtime, a, primary)
            assertFalse(runtime.bind(b, sourceContexts.getValue(a), World.ISOLATED))
            bind(runtime, b, primary)
            bind(runtime, second, secondObservation)
            assertEquals("INVALID_CONTEXT", runtime.dispatch(b, sourceContexts.getValue(a), World.ISOLATED, getRequest).wire.error)
            val mutation = call(runtime, a, World.ISOLATED, """{"method":"storage.local.set","args":[{"hidden":42}]}""")
            assertEquals(JsonNull, mutation.wire["value"])
            assertEquals(listOf(a), mutation.events.map { it.destination })
            assertEquals(JsonPrimitive(42), call(runtime, a, World.ISOLATED, getRequest).wire["value"]!!.jsonObject["hidden"])
            assertEquals(JsonObject(emptyMap()), call(runtime, b, World.ISOLATED, getRequest).wire["value"])
            assertEquals(JsonObject(emptyMap()), call(runtime, second, World.ISOLATED, getRequest).wire["value"])
            val claim = """{"method":"storage.local.get","args":[],"extension":"spoofed"}"""
            assertEquals("MALFORMED_REQUEST", call(runtime, b, World.ISOLATED, claim).wire.error)
            assertEquals("MALFORMED_REQUEST", call(runtime, b, World.ISOLATED,
                """{"method":"storage.local.get","args":[],"args":[]}""").wire.error)
            assertEquals("MALFORMED_REQUEST", call(runtime, b, World.ISOLATED,
                """{"method":"storage.local.get","args":[{"default":notJson}]}""").wire.error)
            runtime.closeSession(observation().session)
            assertFalse(runtime.isLive(a))
            assertTrue(runtime.isLive(second))
        }
    }

    @Test
    fun updateRevokesOldEndpointsAndTakesEffectOnNextDocument() {
        val registry = InstallationStore(Files.createDirectories(base.resolve("registrations")))
        ExtensionRuntime(registry, LocalStorage(Files.createDirectories(base.resolve("data"))), RunAt.entries.toSet()).use { runtime ->
            val prepared = syntheticZip("Update").use { registry.prepareLocal(it, isDirectory = false) }
            assertTrue(registry.list().isEmpty())
            val first = runtime.installPrepared(prepared, setOf("storage"), updateId = null)
            assertFalse(first.enabled)
            val id = first.identity.extensionId
            runtime.setEnabled(id, true)
            val observation = observation()
            val old = runtime.openDocument(observation)!!
            val endpoint = runtime.phase(old, RunAt.DOCUMENT_IDLE).batches.single().endpoint
            bind(runtime, endpoint, observation)
            assertTrue(runtime.isLive(endpoint))
            val current = registry.get(id)
            assertEquals(current.generation, runtime.setEnabled(id, true).generation)
            assertTrue(runtime.isLive(endpoint))
            val update = syntheticZip("Update", "2").use { registry.prepareLocal(it, isDirectory = false) }
            assertEquals("1", registry.get(id).manifest.version.text)
            val revised = runtime.installPrepared(update, setOf("storage"), updateId = id)
            assertEquals(id, revised.identity.extensionId)
            assertNotEquals(first.identity, revised.identity)
            assertFalse(runtime.isLive(endpoint))
            assertEquals(old, runtime.openDocument(observation.copy(url = "http://localhost/first.html#changed")))
            assertTrue(runtime.phase(old, RunAt.DOCUMENT_IDLE).batches.isEmpty())
            runtime.setEnabled(id, true)
            val next = runtime.openDocument(observation.copy(document = DocumentKey("new")))!!
            val fresh = runtime.phase(next, RunAt.DOCUMENT_IDLE).batches.single().endpoint
            assertTrue(runtime.metadata(fresh)!!.manifestText.contains("\"version\":\"2\""))
        }
    }

    @Test
    fun revokingStorageInvalidatesTheOldEndpointWithoutDeletingData() {
        newRuntime().use { runtime ->
            val installed = runtime.installZip(syntheticZip("Storage consent"), setOf("storage"))
            runtime.setEnabled(installed.id, true)
            val first = observation()
            val old = runtime.openDocument(first)!!
            val endpoint = runtime.phase(old, RunAt.DOCUMENT_IDLE).batches.single().endpoint
            bind(runtime, endpoint, first)
            assertEquals(JsonNull, call(runtime, endpoint, World.ISOLATED,
                """{"method":"storage.local.set","args":[{"value":1}]}""").wire["value"])
            val revised = runtime.revokeStorage(installed.id)
            assertTrue(revised.enabled)
            assertFalse(runtime.isLive(endpoint))
            assertEquals("INVALID_CONTEXT", call(runtime, endpoint, World.ISOLATED, getRequest).wire.error)
            val next = first.copy(document = DocumentKey("new"))
            val fresh = runtime.phase(runtime.openDocument(next)!!, RunAt.DOCUMENT_IDLE).batches.single().endpoint
            bind(runtime, fresh, next)
            assertEquals("PERMISSION_DENIED", call(runtime, fresh, World.ISOLATED, getRequest).wire.error)
        }
        val installed = InstallationStore(base.resolve("registrations")).list().single()
        assertTrue(installed.grantedPermissions.isEmpty())
        assertEquals(JsonPrimitive(1), LocalStorage(base.resolve("data"))
            .get(dev.cem.runtime.storage.StoragePartition(partition, installed.id))["value"])
    }

    @Test
    fun scriptBatchesAreBoundedBeforeResourceReads() {
        newRuntime().use { runtime ->
            val extension = runtime.installZip(syntheticZip("bounded-scripts"))
            runtime.setEnabled(extension.id, true)
            val document = checkNotNull(runtime.openDocument(observation()))
            val failure = org.junit.Assert.assertThrows(dev.cem.runtime.install.InstallException::class.java) {
                runtime.phase(document, RunAt.DOCUMENT_IDLE, maxScriptBytes = 1)
            }
            assertEquals(dev.cem.runtime.install.InstallFailure.LIMIT_EXCEEDED, failure.failure)
            assertTrue(runtime.phase(document, RunAt.DOCUMENT_IDLE).batches.isEmpty())
        }
    }

    @Test
    fun resourceReadsUseTheInstalledGenerationAndRespectLeaseRevocation() {
        newRuntime().use { runtime ->
            val extension = runtime.installZip(syntheticZip("resource-test"))
            runtime.setEnabled(extension.id, true)
            val observation = observation()
            val document = checkNotNull(runtime.openDocument(observation))
            val endpoint = runtime.phase(document, RunAt.DOCUMENT_IDLE).batches.single().endpoint
            bind(runtime, endpoint, observation)
            val context = sourceContexts.getValue(endpoint)
            val url = "chrome-extension://${extension.id}/one.js"
            val loaded = runtime.loadExtensionResource(endpoint, context, World.ISOLATED, url)
                as dev.cem.runtime.resource.ResourceManager.Result.Loaded
            assertEquals("/* first */", loaded.data.decodeToString())
            assertEquals(dev.cem.runtime.resource.ResourceManager.Result.Denied,
                runtime.loadExtensionResource(endpoint, context, World.MAIN, url))
            runtime.setEnabled(extension.id, false)
            assertEquals(dev.cem.runtime.resource.ResourceManager.Result.Denied,
                runtime.loadExtensionResource(endpoint, context, World.ISOLATED, url))
        }
    }

    private fun assertFixture(result: JsonObject, expectedVisits: String, storageId: String) {
        val first = result["first"]!!.jsonObject
        assertEquals(JsonPrimitive("ready"), first["a"])
        assertEquals(JsonPrimitive("ready"), first["b"])
        assertEquals(JsonPrimitive(false), first["aVisible"])
        assertEquals(JsonPrimitive(false), first["bVisible"])
        assertEquals(JsonPrimitive("undefined"), result["mainApi"])
        val attrs = result["attrs"]!!.jsonObject
        assertEquals(JsonPrimitive(expectedVisits), attrs["data-cem-visits"])
        assertEquals(JsonPrimitive(storageId), attrs["data-cem-storage-id"])
    }

    private fun installFixture(runtime: ExtensionRuntime, name: String) {
        val extension = runtime.installZip(fixtureZip(name))
        runtime.setEnabled(extension.identity.extensionId, true)
    }

    private fun fixtureZip(name: String): ByteArrayInputStream = zip(listOf("manifest.json", "content.js").associateWith {
        Files.readAllBytes(root.resolve("tests/fixtures/$name/$it"))
    })

    private fun syntheticZip(name: String, version: String = "1"): ByteArrayInputStream = zip(mapOf(
        "manifest.json" to """{"manifest_version":3,"name":"$name","version":"$version","permissions":["storage"],"content_scripts":[{"matches":["http://localhost/*"],"js":["one.js","two.js"]}]}""".toByteArray(),
        "one.js" to "/* first */".toByteArray(), "two.js" to "/* second */".toByteArray(),
    ))

    private fun zip(entries: Map<String, ByteArray>): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { archive ->
            for ((name, contents) in entries) {
                archive.putNextEntry(ZipEntry(name)); archive.write(contents); archive.closeEntry()
            }
        }
        return bytes.toByteArray().inputStream()
    }

    private fun observation(session: String = "fixture-browser", url: String = "http://localhost/first.html", isMainFrame: Boolean = true) =
        DocumentObservation(TransportSessionId(session), ProfileKey("fixture-runtime-profile-$session"),
            FrameKey("fixture-frame"), DocumentKey("initial-document"), partition, url, isMainFrame)

    private fun newRuntime(timings: Set<RunAt> = RunAt.entries.toSet()) = ExtensionRuntime(
        InstallationStore(Files.createDirectories(base.resolve("registrations"))),
        LocalStorage(Files.createDirectories(base.resolve("data"))), timings,
    )

    private inner class FixtureHost : AutoCloseable {
        private val child = ProcessBuilder("node", root.resolve("tests/runtime-fixture-host.mjs").toString(),
            root.resolve("app/src/main/resources/dev/cem/runtime/content-api.js").toString(),
            root.resolve("tests/fixtures/first.html").toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val output = child.inputStream.bufferedReader(Charsets.UTF_8)
        private val input = child.outputStream.bufferedWriter(Charsets.UTF_8)

        fun run(runtime: ExtensionRuntime, observation: DocumentObservation, start: List<ScriptBatch>, idle: List<ScriptBatch>): JsonObject {
            val endpoints = (start + idle).map { it.endpoint }.distinct()
            fun encodeBatches(batches: List<ScriptBatch>) = JsonArray(batches.map { batch ->
                val info = checkNotNull(runtime.metadata(batch.endpoint))
                buildJsonObject {
                    put("endpoint", endpoints.indexOf(batch.endpoint))
                    put("metadata", buildJsonObject {
                        put("id", info.id); put("manifestText", info.manifestText); put("storageAllowed", info.storageAllowed)
                    })
                    put("files", JsonArray(batch.files.map { source -> buildJsonObject {
                        put("path", source.path); put("text", source.text)
                    } }))
                }
            })
            send(buildJsonObject { put("kind", "run"); put("start", encodeBatches(start)); put("idle", encodeBatches(idle)) })
            while (true) {
                val frame = Json.parseToJsonElement(checkNotNull(output.readLine()) { "Fixture Host exited before result" }).jsonObject
                if (frame["kind"] == JsonPrimitive("result")) return frame
                val endpoint = endpoints[frame.getValue("endpoint").jsonPrimitive.int]
                if (frame["kind"] == JsonPrimitive("world")) {
                    bind(runtime, endpoint, observation)
                    continue
                }
                assertEquals(JsonPrimitive("rpc"), frame["kind"])
                val reply = call(runtime, endpoint, World.ISOLATED, frame.getValue("raw").jsonPrimitive.content)
                send(buildJsonObject {
                    put("kind", "reply"); put("id", frame.getValue("id")); put("wire", reply.wire)
                    put("events", JsonArray(reply.events.filter { runtime.isLive(it.destination) }.mapNotNull { event ->
                        val destination = endpoints.indexOf(event.destination)
                        if (destination < 0) null else buildJsonObject {
                            put("destination", destination); put("name", event.name); put("arguments", event.arguments)
                        }
                    }))
                })
            }
        }

        private fun send(message: JsonObject) {
            input.write(message.toString()); input.newLine(); input.flush()
        }

        override fun close() {
            input.close()
            if (!child.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) child.destroyForcibly()
            output.close()
        }
    }

    private companion object {
        const val getRequest = """{"method":"storage.local.get","args":[]}"""
        val JsonObject.error: String? get() = get("error")?.jsonPrimitive?.content
    }
}
