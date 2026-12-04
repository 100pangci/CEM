package dev.cem.manager

import dev.cem.contract.CapabilityEvidence
import dev.cem.contract.CapabilityRecord
import dev.cem.contract.CapabilityRegistry
import dev.cem.contract.CapabilityRequirement
import dev.cem.contract.CapabilityStatus
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.HostBuildIdentity
import dev.cem.contract.HostCapability
import dev.cem.contract.InstallationRef
import dev.cem.contract.World
import dev.cem.host.BrowserSessionKey
import dev.cem.host.HostContentsKey
import dev.cem.host.HostDocumentKey
import dev.cem.host.HostExecutionContextKey
import dev.cem.host.HostFrameHostId
import dev.cem.host.HostFrameKey
import dev.cem.host.HostProfileKey
import dev.cem.host.HostTabKey
import dev.cem.host.execution.BrowserContextEvidence
import dev.cem.host.execution.BrowserDocumentEvidence
import dev.cem.host.execution.BrowserIdentitySource
import dev.cem.host.execution.BrowserTargetSession
import dev.cem.runtime.ExtensionRuntime
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.manifest.RunAt
import dev.cem.runtime.storage.LocalStorage
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AttestedBrowserExecutionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun observationAloneDoesNotOpenDocumentAndSameUrlTabsStaySeparate() = fixture { source, adapter, _ ->
        val first = source.frame(1)
        val other = source.frame(2)
        assertNull(adapter.open(first))
        val proof = source.commit(first)
        source.docs[other] = proof // Same URL, but no browser correlation for the other tab.
        assertNull(adapter.open(other))
        source.commit(other)
        val one = requireNotNull(adapter.open(first))
        val two = requireNotNull(adapter.open(other))
        assertNotEquals(one, two)
        assertNull(adapter.phase(one, RunAt.DOCUMENT_START))
        assertNotEquals(adapter.endpoint(one), adapter.endpoint(two))
    }

    @Test
    fun realmRequiresExactInstallationFrameTargetConnectionAndIsolatedWorld() = fixture { source, adapter, install ->
        val frame = source.frame(1)
        val doc = source.commit(frame)
        val handle = requireNotNull(adapter.open(frame))
        val endpoint = adapter.endpoint(handle)
        val valid = source.context(doc, install)
        val invalid = listOf(
            valid.copy(world = World.MAIN),
            valid.copy(world = World.UNKNOWN),
            valid.copy(installation = install.copy(generation = install.generation + 1)),
            valid.copy(frameId = "other-frame"),
            valid.copy(activation = id()),
            valid.copy(targetSession = valid.targetSession.copy(sessionId = "other-session")),
            valid.copy(targetSession = valid.targetSession.copy(targetId = "other-target")),
            valid.copy(context = valid.context.copy(connection = id())),
            valid.copy(context = valid.context.copy(document = doc.document.copy(hostDocumentToken = id()))),
        )
        for (evidence in invalid) {
            source.contexts[frame] = evidence
            assertNull(adapter.bind(handle, endpoint))
        }
        source.contexts[frame] = valid
        val other = requireNotNull(adapter.open(source.frame(2).also { source.commit(it) }))
        assertNull(adapter.bind(other, endpoint))
        val realm = requireNotNull(adapter.bind(handle, endpoint))
        assertEquals(realm, adapter.bind(handle, endpoint))
        val unrelatedSender = valid.copy(context = valid.context.copy(uniqueContext = id().toString()))
        assertNull(adapter.dispatch(realm, unrelatedSender, STORAGE))
        assertEquals("{\"value\":{}}", adapter.dispatch(realm, valid, STORAGE)?.wire)
        source.contexts[frame] = unrelatedSender
        assertNull(adapter.dispatch(realm, valid, STORAGE))
        assertNull(adapter.bind(handle, endpoint))
    }

    @Test
    fun sameUrlReloadDisconnectAndOopifDetachRevokeOnlyTheirScopes() = fixture { source, adapter, install ->
        val main = source.frame(1)
        val child = source.frame(1, child = true)
        val independent = source.frame(2)
        fun bind(frame: HostFrameKey): Pair<AttestedBrowserExecution.Document, AttestedBrowserExecution.Realm> {
            source.context(source.commit(frame), install)
            val document = requireNotNull(adapter.open(frame))
            return document to requireNotNull(adapter.bind(document, adapter.endpoint(document)))
        }
        val (original, oldRealm) = bind(main)
        val oldSender = source.contexts.getValue(main)
        val (_, childRealm) = bind(child)
        val childSender = source.contexts.getValue(child)
        val (_, independentRealm) = bind(independent)
        val independentSender = source.contexts.getValue(independent)
        val detached = requireNotNull(source.docs.remove(child)).targetSession
        adapter.invalidateTarget(detached)
        assertNull(adapter.dispatch(childRealm, childSender, STORAGE))
        assertNotNull(adapter.dispatch(oldRealm, oldSender, STORAGE))

        val (reloaded, newRealm) = bind(main)
        val newSender = source.contexts.getValue(main)
        assertNotEquals(original, reloaded)
        assertNull(adapter.phase(original, RunAt.DOCUMENT_IDLE))
        assertNull(adapter.dispatch(oldRealm, oldSender, STORAGE))
        assertNotNull(adapter.dispatch(newRealm, newSender, STORAGE))
        adapter.invalidateContents(main.contents)
        assertNull(adapter.dispatch(newRealm, newSender, STORAGE))
        assertNotNull(adapter.dispatch(independentRealm, independentSender, STORAGE))
        adapter.close()
        assertNull(adapter.dispatch(independentRealm, independentSender, STORAGE))
        assertNull(adapter.open(independent))
    }

    @Test
    fun storageEventsReachLiveTabsButNotStaleDocumentsOrReplacedWorlds() = fixture { source, adapter, install ->
        fun open(tab: Int): Triple<String, AttestedBrowserExecution.Realm, BrowserContextEvidence> {
            val frame = source.frame(tab)
            val sender = source.context(source.commit(frame), install)
            val document = requireNotNull(adapter.open(frame))
            val endpoint = adapter.endpoint(document)
            return Triple(endpoint, requireNotNull(adapter.bind(document, endpoint)), sender)
        }
        val (writerEndpoint, writerRealm, writer) = open(1)
        val liveEndpoint = open(2).first
        val (_, navigatingRealm, navigating) = open(3)
        val (_, replacedRealm, replaced) = open(4)
        val initialWrite = requireNotNull(adapter.dispatch(writerRealm, writer, WRITE_FIRST))
        assertEquals(4, initialWrite.events.size)

        // The source has advanced, but neither host invalidation has been delivered yet.
        source.commit(source.frame(3))
        source.context(source.docs.getValue(source.frame(4)), install)
        val write = requireNotNull(adapter.dispatch(writerRealm, writer, WRITE_SECOND))
        assertEquals("{\"value\":null}", write.wire)
        assertEquals(setOf(writerEndpoint, liveEndpoint), write.events.map { it.endpoint }.toSet())
        assertEquals(listOf("storage.onChanged", "storage.onChanged"), write.events.map { it.name })
        assertNull(adapter.dispatch(navigatingRealm, navigating, STORAGE))
        assertNull(adapter.dispatch(replacedRealm, replaced, STORAGE))
        assertEquals("{\"value\":{\"visits\":2}}", adapter.dispatch(writerRealm, writer, STORAGE)?.wire)
    }

    @Test
    fun replyIsDroppedIfSenderWorldChangesDuringDispatch() = fixture { source, adapter, install ->
        val frame = source.frame(1)
        val proof = source.commit(frame)
        val sender = source.context(proof, install)
        val document = requireNotNull(adapter.open(frame))
        val realm = requireNotNull(adapter.bind(document, adapter.endpoint(document)))
        var reads = 0
        source.beforeContextRead = {
            if (++reads == 2) source.context(proof, install)
        }
        assertNull(adapter.dispatch(realm, sender, STORAGE))
        assertEquals(2, reads)
        assertNull(adapter.dispatch(realm, sender, STORAGE))
    }

    @Test
    fun messageRoundTripUsesOnlyTheBoundSenderAndReceiver() = fixture { source, adapter, install ->
        val (origin, originProof) = adapter.attach(source, source.frame(1), install)
        val (receiver, receiverProof) = adapter.attach(source, source.frame(2), install)
        val (bystander, bystanderProof) = adapter.attach(source, source.frame(3), install)
        assertFalse(adapter.listenForMessages(receiver, bystanderProof, true))
        assertTrue(adapter.listenForMessages(receiver, receiverProof, true))

        val request = adapter.sendMessage(origin, originProof, """{"n":1}""") as ExecutionMessageSend.Queued
        assertTrue(adapter.drainEvents(receiver, bystanderProof).isEmpty())
        val received = adapter.drainEvents(receiver, receiverProof).single()
        assertEquals("runtime.onMessage", received.name)
        val arguments = Json.parseToJsonElement(received.arguments).jsonArray
        assertEquals("""{"n":1}""", arguments.first().toString())
        assertEquals(JsonPrimitive(request.requestToken), arguments.last())
        assertFalse(adapter.respondToMessage(bystander, bystanderProof, request.requestToken, "false"))
        assertFalse(adapter.messageWithoutResponse(receiver, bystanderProof, request.requestToken))
        assertTrue(adapter.respondToMessage(receiver, receiverProof, request.requestToken, "true"))
        assertFalse(adapter.respondToMessage(receiver, receiverProof, request.requestToken, "false"))

        val response = adapter.drainEvents(origin, originProof).single()
        assertEquals("runtime.onMessageResponse", response.name)
        assertEquals(listOf(JsonPrimitive(request.requestToken), JsonPrimitive(true)),
            Json.parseToJsonElement(response.arguments).jsonArray.take(2))
        assertTrue(adapter.drainEvents(origin, originProof).isEmpty())
    }

    @Test
    fun queuedMessageIsNotDeliveredIfReceiverWorldChangesWhileDraining() = fixture { source, adapter, install ->
        val (origin, originProof) = adapter.attach(source, source.frame(1), install)
        val frame = source.frame(2)
        val (receiver, receiverProof) = adapter.attach(source, frame, install)
        assertTrue(adapter.listenForMessages(receiver, receiverProof, true))
        val request = adapter.sendMessage(origin, originProof, "null") as ExecutionMessageSend.Queued

        var reads = 0
        source.beforeContextRead = {
            if (++reads == 2) source.context(source.docs.getValue(frame), install)
        }
        assertTrue(adapter.drainEvents(receiver, receiverProof).isEmpty())
        assertEquals(2, reads)
        source.beforeContextRead = null
        assertFalse(adapter.respondToMessage(receiver, receiverProof, request.requestToken, "true"))
        val (replacement, replacementProof) = adapter.attach(source, frame, install)
        assertTrue(adapter.listenForMessages(replacement, replacementProof, true))
        assertTrue(adapter.drainEvents(replacement, replacementProof).isEmpty())
        assertFalse(adapter.respondToMessage(replacement, replacementProof, request.requestToken, "true"))
    }

    @Test
    fun rejectsOffRecordForeignOrUnstableProfileBindings() = fixture { source, adapter, install ->
        val offRecord = source.frame(1, profile = source.profile.copy(offTheRecord = true))
        source.commit(offRecord)
        assertNull(adapter.open(offRecord))
        val foreign = source.frame(2, profile = source.profile.copy(browser = BrowserSessionKey(id())))
        source.commit(foreign)
        assertNull(adapter.open(foreign))
        val accepted = source.frame(3)
        val proof = source.commit(accepted)
        source.context(proof, install)
        val handle = requireNotNull(adapter.open(accepted))
        val realm = requireNotNull(adapter.bind(handle, adapter.endpoint(handle)))
        val anotherProfile = source.frame(4, profile = source.profile.copy(partition = id()))
        source.commit(anotherProfile)
        assertNull(adapter.open(anotherProfile)) // Same stable partition claimed by another live profile.
        source.docs[accepted] = proof.copy(stableProfileId = id())
        assertNull(adapter.open(accepted))
        assertNull(adapter.dispatch(realm, source.contexts.getValue(accepted), STORAGE))
    }

    @Test
    fun reactivationOfSameNativeDocumentCannotReuseItsPreviousContext() = fixture { source, adapter, install ->
        val frame = source.frame(1)
        val proof = source.commit(frame)
        val old = requireNotNull(adapter.open(frame))
        val endpoint = adapter.endpoint(old)
        val oldSender = source.context(proof, install)
        val oldRealm = requireNotNull(adapter.bind(old, endpoint))
        source.docs.remove(frame)
        adapter.invalidateFrame(frame)
        val restored = proof.copy(activation = id())
        source.docs[frame] = restored
        val next = requireNotNull(adapter.open(frame))
        val nextEndpoint = adapter.endpoint(next)
        assertNotEquals(endpoint, nextEndpoint)
        assertNull(adapter.bind(next, nextEndpoint)) // Still the realm from before deactivation.
        assertNull(adapter.dispatch(oldRealm, oldSender, STORAGE))
        source.context(restored, install)
        assertNotNull(adapter.bind(next, nextEndpoint))
    }

    @Test
    fun defaultGateRejectsEvenAnInternallyConsistentObservation() = runtimeFixture { runtime, _ ->
        val source = FakeSource()
        val frame = source.frame(1)
        source.commit(frame)
        AttestedBrowserExecution(runtime, source).use { assertNull(it.open(frame)) }
    }

    @Test
    fun ambiguousTargetAcrossTwoTabsClosesAuthority() = fixture { source, adapter, _ ->
        val one = source.frame(1)
        val two = source.frame(2)
        val first = source.commit(one)
        val handle = requireNotNull(adapter.open(one))
        val second = source.commit(two)
        source.docs[two] = second.copy(targetSession = first.targetSession)
        assertNull(adapter.open(two))
        assertNull(adapter.phase(handle, RunAt.DOCUMENT_IDLE))
    }

    @Test
    fun verifiedTopLevelSingleWorldDoesNotRequireNestedFramesOrMultipleWorlds() =
        fixture(nestedFrames = false) { source, adapter, install ->
            val main = source.frame(1)
            val child = source.frame(1, child = true)
            source.commit(child)
            assertNull(adapter.open(child))
            val sender = source.context(source.commit(main), install)
            val document = requireNotNull(adapter.open(main))
            val realm = requireNotNull(adapter.bind(document, adapter.endpoint(document)))
            assertEquals("{\"value\":{}}", adapter.dispatch(realm, sender, STORAGE)?.wire)
        }

    private fun AttestedBrowserExecution.attach(
        source: FakeSource,
        frame: HostFrameKey,
        installation: InstallationRef,
    ): Pair<AttestedBrowserExecution.Realm, BrowserContextEvidence> {
        val evidence = source.context(source.commit(frame), installation)
        val document = requireNotNull(open(frame))
        return requireNotNull(bind(document, endpoint(document))) to evidence
    }

    private fun AttestedBrowserExecution.endpoint(document: AttestedBrowserExecution.Document): String =
        requireNotNull(phase(document, RunAt.DOCUMENT_IDLE)).batches.single().endpoint

    private fun fixture(
        nestedFrames: Boolean = true,
        action: (FakeSource, AttestedBrowserExecution, InstallationRef) -> Unit,
    ) = runtimeFixture { runtime, install ->
            val source = FakeSource()
            val build = HostBuildIdentity("fixture.browser", "1", 1, "a".repeat(64), "fixture")
            val requirements = AttestedBrowserExecution.IDENTITY_REQUIREMENTS + listOfNotNull(
                AttestedBrowserExecution.NESTED_FRAME_REQUIREMENT.takeIf { nestedFrames },
                CapabilityRequirement(HostCapability.DOCUMENT_IDLE, "content_script.document_idle"),
                CapabilityRequirement(HostCapability.DOCUMENT_START, "content_script.document_start"),
            )
            val scenarios = requirements.groupBy({ it.capability }, { it.scenario })
            val verifiedFixture = CapabilityRegistry.from(scenarios.mapValues { (_, scopes) ->
                CapabilityRecord(
                    implementation = CapabilityStatus.VERIFIED,
                    host = CapabilityStatus.VERIFIED,
                    adaptedBuild = build,
                    scenarios = scopes.toSet(),
                    evidence = scopes.map { CapabilityEvidence(build, it, "in-process fake source") },
                )
            }, build)
            AttestedBrowserExecution(runtime, source, verifiedFixture).use { adapter -> action(source, adapter, install) }
        }

    private fun runtimeFixture(action: (ExtensionRuntime, InstallationRef) -> Unit) {
        ExtensionRuntime(
            InstallationStore(temporary.newFolder("registry").toPath()),
            LocalStorage(temporary.newFolder("storage").toPath()),
            RunAt.entries.toSet(),
        ).use { runtime ->
            val extension = runtime.setEnabled(runtime.installZip(fixtureZip().inputStream(), setOf("storage")).id, true)
            val install = InstallationRef(ExtensionInstallation(extension.id, extension.identity.installationId), extension.generation)
            action(runtime, install)
        }
    }

    private class FakeSource : BrowserIdentitySource {
        override val browser = BrowserSessionKey(id())
        override val connection = id()
        val profile = HostProfileKey(browser, id(), false)
        private val stable = id()
        private val contents = mutableMapOf<Pair<Int, HostProfileKey>, HostContentsKey>()
        val docs = mutableMapOf<HostFrameKey, BrowserDocumentEvidence>()
        val contexts = mutableMapOf<HostFrameKey, BrowserContextEvidence>()

        fun frame(tab: Int, child: Boolean = false, profile: HostProfileKey = this.profile): HostFrameKey {
            val key = contents.getOrPut(tab to profile) { HostContentsKey(HostTabKey(profile, tab, id()), id()) }
            return HostFrameKey(key, if (child) HostFrameHostId(20, 2) else HostFrameHostId(10, 1))
        }

        fun commit(frame: HostFrameKey): BrowserDocumentEvidence = BrowserDocumentEvidence(
            HostDocumentKey(frame, id()), BrowserTargetSession(connection, id().toString(), id().toString()),
            id().toString(), id(), stable, "https://example.test/", frame.hostId.routingId == 1,
        ).also { docs[frame] = it }

        fun context(proof: BrowserDocumentEvidence, install: InstallationRef): BrowserContextEvidence = BrowserContextEvidence(
            HostExecutionContextKey(proof.document, connection, id().toString()),
            proof.targetSession, proof.frameId, proof.activation, install, World.ISOLATED,
        ).also { contexts[proof.document.frame] = it }

        override fun activeDocument(frame: HostFrameKey) = docs[frame]
        override fun isAtPhase(document: BrowserDocumentEvidence, timing: RunAt) =
            docs[document.document.frame] == document && timing == RunAt.DOCUMENT_IDLE
        var beforeContextRead: (() -> Unit)? = null

        override fun isolatedContext(frame: HostFrameKey, installation: InstallationRef): BrowserContextEvidence? {
            beforeContextRead?.invoke()
            return contexts[frame]
        }
    }

    private companion object {
        const val STORAGE = """{"method":"storage.local.get","args":[]}"""
        const val WRITE_FIRST = """{"method":"storage.local.set","args":[{"visits":1}]}"""
        const val WRITE_SECOND = """{"method":"storage.local.set","args":[{"visits":2}]}"""
        fun id(): UUID = UUID.randomUUID()
        fun fixtureZip(): ByteArray = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                mapOf(
                    "manifest.json" to """{"manifest_version":3,"name":"Identity fixture","version":"1","permissions":["storage"],"content_scripts":[{"matches":["https://example.test/*"],"js":["fixture.js"],"all_frames":true}]}""",
                    "fixture.js" to "void 0;",
                ).forEach { (name, value) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(value.toByteArray())
                    zip.closeEntry()
                }
            }
        }.toByteArray()
    }
}
