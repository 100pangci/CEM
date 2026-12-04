package dev.cem.runtime

import dev.cem.contract.DocumentKey
import dev.cem.contract.FrameKey
import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.contract.TransportSessionId
import dev.cem.contract.World
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.api.ApiErrors
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.manifest.RunAt
import dev.cem.runtime.platform.UnavailableWorkerBackend
import dev.cem.runtime.platform.WorkerPlatform
import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.worker.FakeWorkerBackend
import dev.cem.runtime.worker.ManualWorkerScheduler
import dev.cem.runtime.worker.WorkerDispatchRejection
import dev.cem.runtime.worker.WorkerDispatchResult
import dev.cem.runtime.worker.WorkerEvent
import dev.cem.runtime.worker.WorkerFailureCode
import dev.cem.runtime.worker.WorkerState
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** End-to-end coverage for messaging, event routing, generation and worker lifecycle wiring. */
class PlatformIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val root: Path get() = temporary.root.toPath()
    private var sequence = 0
    private val profiles = mutableMapOf<String, UUID>()

    @Test
    fun messagesRouteBetweenBoundContextsAndSurviveOnlyWhileTheInstallationIsLive() {
        val runtime = newRuntime()
        try {
            val extension = install(runtime)
            val (endpointA, contextA) = bind(runtime, frame = "frame-a", document = "document-a")
            val (endpointB, contextB) = bind(runtime, frame = "frame-b", document = "document-b")
            assertTrue(runtime.listenForMessages(endpointA, contextA, World.ISOLATED, true))
            assertTrue(runtime.listenForMessages(endpointB, contextB, World.ISOLATED, true))

            val token = (runtime.sendMessage(
                endpointA, contextA, World.ISOLATED, """{"number":1.5}""",
            ) as RuntimeMessageSend.Queued).requestToken
            assertTrue(runtime.drainRuntimeEvents(endpointA, contextA, World.ISOLATED).isEmpty())

            val incoming = runtime.drainRuntimeEvents(endpointB, contextB, World.ISOLATED).single()
            assertEquals("runtime.onMessage", incoming.name)
            assertEquals("""{"number":1.5}""", incoming.arguments[0].toString())
            val sender = incoming.arguments[1].jsonObject
            assertEquals(extension.id, sender.getValue("id").jsonPrimitive.content)
            assertEquals("frame-a", sender.getValue("frameId").jsonPrimitive.content)
            assertEquals("document-a", sender.getValue("documentId").jsonPrimitive.content)
            assertEquals(token, incoming.arguments[2].jsonPrimitive.content)

            assertFalse(runtime.respondToMessage(endpointA, contextA, World.ISOLATED, token, "true"))
            assertTrue(runtime.respondToMessage(endpointB, contextB, World.ISOLATED, token, """{"ok":true}"""))
            assertFalse(runtime.respondToMessage(endpointB, contextB, World.ISOLATED, token, "false"))

            val response = runtime.drainRuntimeEvents(endpointA, contextA, World.ISOLATED).single()
            assertEquals("runtime.onMessageResponse", response.name)
            assertEquals(token, response.arguments[0].jsonPrimitive.content)
            assertEquals("""{"ok":true}""", response.arguments[1].toString())
            assertEquals(JsonNull, response.arguments[2])
            assertTrue(runtime.drainRuntimeEvents(endpointA, contextA, World.ISOLATED).isEmpty())

            // A second delivery cannot reuse the consumed token.
            assertFalse(runtime.respondToMessage(endpointB, contextB, World.ISOLATED, token, "false"))

            runtime.setEnabled(extension.id, false)
            assertEquals(
                RuntimeMessageSend.Rejected("INVALID_CONTEXT"),
                runtime.sendMessage(endpointA, contextA, World.ISOLATED, "null"),
            )
            assertTrue(runtime.drainRuntimeEvents(endpointB, contextB, World.ISOLATED).isEmpty())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun portsAreBidirectionalAndDisconnectOnRequestOrRevocation() {
        val runtime = newRuntime()
        try {
            val extension = install(runtime)
            val (endpointA, contextA) = bind(runtime, frame = "port-a", document = "port-doc-a")
            val (endpointB, contextB) = bind(runtime, frame = "port-b", document = "port-doc-b")
            assertTrue(runtime.listenForPorts(endpointB, contextB, World.ISOLATED, true))

            val portToken = (runtime.connectPort(
                endpointA, contextA, World.ISOLATED, endpointB, "sync",
            ) as RuntimePortOpen.Opened).portToken
            val connected = runtime.drainRuntimeEvents(endpointB, contextB, World.ISOLATED).single()
            assertEquals("runtime.onConnect", connected.name)
            assertEquals(portToken, connected.arguments[0].jsonPrimitive.content)
            assertEquals("sync", connected.arguments[1].jsonPrimitive.content)

            assertTrue(runtime.postPortMessage(endpointA, contextA, World.ISOLATED, portToken, """{"n":1}"""))
            val delivered = runtime.drainRuntimeEvents(endpointB, contextB, World.ISOLATED).single()
            assertEquals("runtime.onPortMessage", delivered.name)
            assertEquals("""{"n":1}""", delivered.arguments[1].toString())

            assertTrue(runtime.postPortMessage(endpointB, contextB, World.ISOLATED, portToken, "true"))
            val reverse = runtime.drainRuntimeEvents(endpointA, contextA, World.ISOLATED).single()
            assertEquals("runtime.onPortMessage", reverse.name)

            assertTrue(runtime.disconnectPort(endpointA, contextA, World.ISOLATED, portToken))
            val disconnected = runtime.drainRuntimeEvents(endpointB, contextB, World.ISOLATED).single()
            assertEquals("runtime.onPortDisconnect", disconnected.name)
            assertEquals(portToken, disconnected.arguments[0].jsonPrimitive.content)
            assertFalse(runtime.postPortMessage(endpointA, contextA, World.ISOLATED, portToken, "null"))

            val second = (runtime.connectPort(
                endpointA, contextA, World.ISOLATED, endpointB, "revoked",
            ) as RuntimePortOpen.Opened).portToken
            runtime.setEnabled(extension.id, false)
            assertFalse(runtime.postPortMessage(endpointA, contextA, World.ISOLATED, second, "null"))
            assertTrue(runtime.drainRuntimeEvents(endpointB, contextB, World.ISOLATED).isEmpty())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun updatesAndUninstallInvalidateMessagesAndEveryOldEndpoint() {
        val runtime = newRuntime()
        try {
            val extension = install(runtime)
            val (oldOrigin, oldOriginContext) = bind(runtime, frame = "update-origin", document = "update-origin-doc")
            val (oldReceiver, oldReceiverContext) = bind(runtime, frame = "update-receiver", document = "update-receiver-doc")
            assertTrue(runtime.listenForMessages(oldOrigin, oldOriginContext, World.ISOLATED, true))
            assertTrue(runtime.listenForMessages(oldReceiver, oldReceiverContext, World.ISOLATED, true))
            val oldToken = (runtime.sendMessage(
                oldOrigin, oldOriginContext, World.ISOLATED, "{\"old\":true}",
            ) as RuntimeMessageSend.Queued).requestToken

            val updated = install(runtime, version = "2", updateId = extension.id)
            assertEquals(extension.id, updated.id)
            assertTrue(updated.generation > extension.generation)
            assertTrue(updated.identity != extension.identity)
            assertNull(runtime.metadata(oldOrigin))
            assertFalse(runtime.respondToMessage(
                oldReceiver, oldReceiverContext, World.ISOLATED, oldToken, "true",
            ))

            val (newOrigin, newOriginContext) = bind(runtime, frame = "updated-origin", document = "updated-origin-doc")
            val (newReceiver, newReceiverContext) = bind(runtime, frame = "updated-receiver", document = "updated-receiver-doc")
            assertTrue(runtime.listenForMessages(newReceiver, newReceiverContext, World.ISOLATED, true))
            val newToken = (runtime.sendMessage(
                newOrigin, newOriginContext, World.ISOLATED, "{\"new\":true}",
            ) as RuntimeMessageSend.Queued).requestToken
            assertEquals("runtime.onMessage", runtime.drainRuntimeEvents(
                newReceiver, newReceiverContext, World.ISOLATED,
            ).single().name)

            runtime.uninstall(extension.id)
            assertNull(runtime.metadata(newOrigin))
            assertFalse(runtime.respondToMessage(
                newReceiver, newReceiverContext, World.ISOLATED, newToken, "true",
            ))
            assertTrue(runtime.drainRuntimeEvents(newOrigin, newOriginContext, World.ISOLATED).isEmpty())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun backgroundWorkerIsRegisteredPerObservedProfileAndDiesWithTheGeneration() {
        val backend = FakeWorkerBackend().apply {
            autoStart = true
            autoComplete = false
        }
        val scheduler = ManualWorkerScheduler()
        val runtime = newRuntime(WorkerPlatform(backend, scheduler, scheduler))
        try {
            val extension = install(runtime)
            val profile = ProfileKey("worker-profile")
            bind(
                runtime,
                frame = "worker-frame",
                document = "worker-doc",
                profile = profile,
                session = "worker-session",
            )
            assertNotNull(runtime.backgroundWorkerSnapshot(extension.id, profile))

            val dispatch = runtime.dispatchBackgroundEvent(extension.id, profile, WorkerEvent("wake", """{"x":1}"""))
            assertTrue(dispatch is WorkerDispatchResult.Accepted)
            val launch = backend.launchAt(0)
            assertEquals(extension.identity, launch.request.installation.installation)
            assertEquals(profile, launch.request.profile)
            assertEquals("worker.js", launch.request.entryPoint)
            assertTrue(launch.instance!!.started)
            assertEquals(1, launch.instance!!.delivered.size)
            assertEquals("wake", launch.instance!!.delivered.single().second.name)
            assertEquals(WorkerState.RUNNING, runtime.backgroundWorkerSnapshot(extension.id, profile)!!.state)

            backend.settle(0, (dispatch as WorkerDispatchResult.Accepted).eventId)
            assertEquals(WorkerState.RUNNING, runtime.backgroundWorkerSnapshot(extension.id, profile)!!.state)
            assertEquals(
                WorkerDispatchRejection.PROFILE_NOT_REGISTERED,
                (runtime.dispatchBackgroundEvent(
                    extension.id,
                    ProfileKey("never-observed"),
                    WorkerEvent("wake"),
                ) as WorkerDispatchResult.Rejected).reason,
            )

            runtime.setEnabled(extension.id, false)
            assertTrue(launch.instance!!.terminated)
            assertNull(runtime.backgroundWorkerSnapshot(extension.id, profile))
            assertEquals(
                WorkerDispatchRejection.NOT_REGISTERED,
                (runtime.dispatchBackgroundEvent(
                    extension.id,
                    profile,
                    WorkerEvent("wake"),
                ) as WorkerDispatchResult.Rejected).reason,
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun workerMetadataUsesTheCommittedGenerationWithoutRequiringStoragePermission() {
        val backend = FakeWorkerBackend().apply { autoStart = true }
        val scheduler = ManualWorkerScheduler()
        newRuntime(WorkerPlatform(backend, scheduler, scheduler)).use { runtime ->
            val extension = install(runtime, grants = emptySet(), version = "2")
            val profile = ProfileKey("worker-metadata")
            bind(runtime, frame = "metadata-frame", document = "metadata-doc", profile = profile)
            assertTrue(runtime.dispatchBackgroundEvent(extension.id, profile, WorkerEvent("wake")) is WorkerDispatchResult.Accepted)
            val launch = backend.launchAt(0).request
            val surface = kotlinx.serialization.json.Json.parseToJsonElement(runtime.describe(launch)).jsonObject
            assertEquals(JsonPrimitive(extension.id), surface["extensionId"])
            assertEquals(JsonArray(listOf(JsonPrimitive("runtime.getManifest"), JsonPrimitive("runtime.getVersion"))), surface["synchronous"])
            assertFalse(surface.toString().contains("storage."))
            val manifestRequest = """{"method":"runtime.getManifest","args":[]}"""
            val manifest = kotlinx.serialization.json.Json.parseToJsonElement(runtime.dispatch(launch, manifestRequest))
                .jsonObject.getValue("value").jsonObject
            assertEquals(JsonPrimitive("2"), manifest["version"])
            assertEquals(JsonPrimitive("worker.js"), manifest.getValue("background").jsonObject["service_worker"])
            assertEquals("""{"value":"2"}""", runtime.dispatch(launch, """{"method":"runtime.getVersion","args":[]}"""))
            assertEquals("""{"error":"API_UNAVAILABLE"}""", runtime.dispatch(launch, """{"method":"runtime.getURL","args":["worker.js"]}"""))

            install(runtime, grants = emptySet(), version = "3", updateId = extension.id)
            assertEquals("", runtime.describe(launch))
            assertEquals("""{"error":"INVALID_CONTEXT"}""", runtime.dispatch(launch, manifestRequest))
        }
    }

    @Test
    fun unavailableWorkerBackendFailsClosedInsteadOfPretendingToRun() {
        val scheduler = ManualWorkerScheduler()
        val runtime = newRuntime(WorkerPlatform(UnavailableWorkerBackend, scheduler, scheduler))
        try {
            val extension = install(runtime)
            val profile = ProfileKey("unavailable-profile")
            bind(runtime, frame = "unavailable-frame", document = "unavailable-doc", profile = profile)

            val dispatch = runtime.dispatchBackgroundEvent(extension.id, profile, WorkerEvent("wake"))
            assertTrue(dispatch is WorkerDispatchResult.Accepted)
            val snapshot = runtime.backgroundWorkerSnapshot(extension.id, profile)!!
            assertEquals(WorkerState.FAILED, snapshot.state)
            assertEquals(WorkerFailureCode.START_REJECTED, snapshot.lastFailure!!.code)
            assertEquals("WORKER_BACKEND_UNAVAILABLE", snapshot.lastFailure!!.detail)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun formalDispatcherUsesSharedServicesAndContextBoundStorageAccess() {
        val runtime = newRuntime()
        try {
            val extension = install(runtime, grants = setOf("storage", "alarms"))
            val session = TransportSessionId("trusted-runtime-session")
            val profile = ProfileKey("trusted-runtime-profile")
            val frame = FrameKey("trusted-runtime-frame")
            val document = DocumentKey("trusted-runtime-document")
            val context = RuntimeContext(session, profile, frame, document, UUID.randomUUID())
            val trusted = checkNotNull(runtime.openTrustedContext(
                InstallationRef(extension.identity, extension.generation), context, UUID.randomUUID(),
            ))

            fun dispatch(method: String, args: String = "[]") = runtime.dispatch(
                trusted.endpoint, context, World.ISOLATED, """{"method":"$method","args":$args}""",
            ).wire

            assertEquals(extension.manifestJson, dispatch("runtime.getManifest")["value"])
            assertTrue("storage.session.get" in runtime.metadata(trusted.endpoint)!!.registeredMethods)
            assertTrue("alarms.create" in runtime.metadata(trusted.endpoint)!!.registeredMethods)
            assertTrue("i18n.getMessage" in runtime.metadata(trusted.endpoint)!!.registeredMethods)
            assertTrue(runtime.metadata(trusted.endpoint)!!.apiSurface.toString().contains("i18n.getMessage"))
            assertNotNull(runtime.metadata(trusted.endpoint)!!.i18nSnapshot)

            dispatch("storage.session.set", """[{"ready":true}]""")
            assertEquals(
                JsonPrimitive(true),
                dispatch("storage.session.get", """["ready"]""")["value"]!!.jsonObject["ready"],
            )
            dispatch("alarms.create", """["one-shot",{"delayInMinutes":0.5,"persistAcrossSessions":false}]""")
            assertEquals("one-shot", dispatch("alarms.get", """["one-shot"]""")["value"]!!.jsonObject["name"]!!.jsonPrimitive.content)

            val (contentEndpoint, contentContext) = bind(runtime, frame = "content-storage-frame", document = "content-storage-document")
            val contentReply = runtime.dispatch(
                contentEndpoint, contentContext, World.ISOLATED,
                """{"method":"storage.session.get","args":["ready"]}""",
            ).wire
            assertEquals("PERMISSION_DENIED", contentReply["error"]!!.jsonPrimitive.content)
            runtime.closeTrustedContext(trusted)
            assertNull(runtime.metadata(trusted.endpoint))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun eventRoutingRequiresLiveEndpointsAndTheApiPermission() {
        val runtime = newRuntime()
        try {
            val unprivileged = install(runtime, grants = emptySet())
            bind(runtime, frame = "event-a", document = "event-doc-a")
            bind(runtime, frame = "event-b", document = "event-doc-b")

            val arguments = JsonArray(listOf(JsonNull))
            assertTrue(runtime.broadcastEvent(unprivileged.id, "storage.onChanged", arguments, "storage").isEmpty())
            assertEquals(2, runtime.broadcastEvent(unprivileged.id, "alarms.onAlarm", arguments, null).size)

            runtime.setEnabled(unprivileged.id, false)
            assertTrue(runtime.broadcastEvent(unprivileged.id, "alarms.onAlarm", arguments, null).isEmpty())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun metadataExposesOnlyPermittedRoutesAndDeliverableEvents() {
        val runtime = newRuntime()
        try {
            val extension = install(runtime, grants = emptySet())
            val (endpoint, _) = bind(runtime, frame = "metadata-a", document = "metadata-doc-a")
            val withoutGrant = checkNotNull(runtime.metadata(endpoint))
            assertTrue("storage.local.get" !in withoutGrant.registeredMethods)
            assertTrue("storage.onChanged" !in withoutGrant.deliveredEvents)
            assertTrue("runtime.onMessage" in withoutGrant.deliveredEvents)

            // A permission edit increments the generation and revokes the old endpoint, so the
            // permitted catalog must be observed through a fresh document bind.
            runtime.setGrantedPermissions(extension.id, setOf("storage"))
            val (grantedEndpoint, _) = bind(runtime, frame = "metadata-b", document = "metadata-doc-b")
            val granted = checkNotNull(runtime.metadata(grantedEndpoint))
            assertTrue("storage.local.get" in granted.registeredMethods)
            assertTrue("storage.onChanged" in granted.deliveredEvents)
        } finally {
            runtime.close()
        }
    }

    private fun install(
        runtime: ExtensionRuntime,
        grants: Set<String> = setOf("storage"),
        version: String = "1",
        updateId: String? = null,
    ): InstalledExtension {
        val requestedPermissions = grants + "storage"
        val permissionJson = requestedPermissions.sorted().joinToString(prefix = "[", postfix = "]") { JsonPrimitive(it).toString() }
        val manifest = """
            {
              "manifest_version": 3,
              "name": "platform integration",
              "version": "$version",
              "permissions": $permissionJson,
              "background": {"service_worker": "worker.js"},
              "action": {"default_popup": "popup.html"},
              "options_ui": {"page": "options.html"},
              "content_scripts": [{"matches": ["http://localhost/*"], "js": ["content.js"]}]
            }
        """.trimIndent()
        val installed = runtime.installZip(
            zip(
                mapOf(
                    "manifest.json" to manifest.toByteArray(),
                    "content.js" to "globalThis.platform = true;".toByteArray(),
                    "worker.js" to "globalThis.worker = true;".toByteArray(),
                    "popup.html" to "<!doctype html><title>popup</title>".toByteArray(),
                    "options.html" to "<!doctype html><title>options</title>".toByteArray(),
                ),
            ).inputStream(),
            grants,
            updateId,
        )
        // Enabling increments the generation; callers must receive the enabled revision.
        return runtime.setEnabled(installed.id, true)
    }

    private fun bind(
        runtime: ExtensionRuntime,
        frame: String,
        document: String,
        profile: ProfileKey = ProfileKey("platform-profile"),
        session: String = "platform-session",
    ): Pair<RuntimeEndpoint, RuntimeContext> {
        val observation = DocumentObservation(
            TransportSessionId(session),
            profile,
            FrameKey(frame),
            DocumentKey(document),
            profiles.getOrPut(profile.value) { UUID.randomUUID() },
            "http://localhost/$document.html",
            true,
        )
        val handle = checkNotNull(runtime.openDocument(observation))
        val endpoint = runtime.phase(handle, RunAt.DOCUMENT_IDLE).batches.single().endpoint
        val context = RuntimeContext(
            observation.session,
            observation.profile,
            observation.frame,
            observation.document,
            UUID.randomUUID(),
        )
        assertTrue(runtime.bind(endpoint, context, World.ISOLATED))
        return endpoint to context
    }

    private fun newRuntime(platform: WorkerPlatform = WorkerPlatform()): ExtensionRuntime {
        val index = sequence++
        return ExtensionRuntime(
            InstallationStore(Files.createDirectories(root.resolve("store-$index"))),
            LocalStorage(Files.createDirectories(root.resolve("storage-$index"))),
            RunAt.entries.toSet(),
            platform = platform,
        )
    }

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
}
