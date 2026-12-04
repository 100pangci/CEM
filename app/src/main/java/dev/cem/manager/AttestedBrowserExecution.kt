package dev.cem.manager

import dev.cem.contract.CapabilityRegistry
import dev.cem.contract.CapabilityRequirement
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.HostCapability
import dev.cem.contract.InstallationRef
import dev.cem.contract.World
import dev.cem.host.HostContentsKey
import dev.cem.host.HostFrameKey
import dev.cem.host.HostProfileKey
import dev.cem.host.execution.BrowserContextEvidence
import dev.cem.host.execution.BrowserDocumentEvidence
import dev.cem.host.execution.BrowserIdentitySource
import dev.cem.host.execution.BrowserTargetSession
import dev.cem.runtime.ExtensionRuntime
import dev.cem.runtime.manifest.RunAt
import java.util.UUID

/**
 * Identity-to-Runtime adapter for an independently authenticated browser source.
 *
 * No page payload or management wire can open a document or bind an execution context here. The
 * caller supplies a frame selector, not evidence. The source supplies the current joint proof;
 * this adapter owns opaque handles and rechecks the proof before each use. A backend must also
 * address browser execution to that exact context and serialize it with invalidation. Returning
 * a script plan is not permission to evaluate it in whichever context happens to be current.
 *
 * Not constructed in Play Chrome production: there is no verified ordinary-tab source yet.
 */
internal class AttestedBrowserExecution(
    runtime: ExtensionRuntime,
    private val source: BrowserIdentitySource,
    capabilities: CapabilityRegistry = CapabilityRegistry.production,
) : AutoCloseable {
    class Document internal constructor()
    class Realm internal constructor()

    private data class Profile(val key: String, val stable: UUID)
    private class State(
        val handle: Document,
        val evidence: BrowserDocumentEvidence,
        val profile: Profile,
        val frame: String = fresh(),
        val document: String = fresh(),
        val planned: MutableMap<String, InstallationRef> = linkedMapOf(),
    )

    private class Binding(
        val state: State,
        val evidence: BrowserContextEvidence,
        val endpoint: String,
        val context: String,
    )

    private val browser = source.browser
    private val connection = source.connection
    private val session = fresh()
    private val verified = capabilities.negotiate(IDENTITY_REQUIREMENTS).allowed
    private val nestedFramesVerified = capabilities.negotiate(listOf(NESTED_FRAME_REQUIREMENT)).allowed
    private val allowedTimings = RunAt.entries.filter { timing ->
        val capability = when (timing) {
            RunAt.DOCUMENT_START -> HostCapability.DOCUMENT_START
            RunAt.DOCUMENT_END -> HostCapability.DOCUMENT_END
            RunAt.DOCUMENT_IDLE -> HostCapability.DOCUMENT_IDLE
        }
        capabilities.negotiate(listOf(CapabilityRequirement(capability, "content_script.${timing.wireName}"))).allowed
    }.toSet()
    private val profiles = linkedMapOf<HostProfileKey, Profile>()
    private val documents = linkedMapOf<HostFrameKey, State>()
    private val handles = linkedMapOf<Document, State>()
    private val realms = linkedMapOf<Realm, Binding>()
    private val bridge = RuntimeExecutionBridge(runtime) { profile ->
        profiles.values.singleOrNull { it.key == profile.value }?.stable
            ?: throw RuntimeExecutionFailure("PROFILE_PARTITION_UNVERIFIED")
    }
    private var closed = false

    @Synchronized
    fun open(frame: HostFrameKey): Document? {
        if (closed || !verified) return null
        val proof = observe(frame)
        documents[frame]?.let { previous ->
            if (previous.evidence == proof) return previous.handle
            revoke(previous)
        }
        if (proof == null || documents.size >= MAX_DOCUMENTS) return null
        if (documents.values.any { previous ->
                val other = previous.evidence
                other.targetSession.targetId == proof.targetSession.targetId &&
                    (other.document.frame.contents != frame.contents || other.targetSession != proof.targetSession ||
                        other.frameId == proof.frameId)
            }
        ) {
            close() // Ambiguous target ownership or a second source claiming the same browser frame.
            return null
        }
        val hostProfile = frame.contents.tab.profile
        val profile = profiles[hostProfile]?.takeIf { it.stable == proof.stableProfileId }
        if (profiles.containsKey(hostProfile) && profile == null) {
            close() // The source changed the stable partition of a live browser profile.
            return null
        }
        val partition = profile ?: run {
            if (profiles.size >= MAX_PROFILES || profiles.values.any { it.stable == proof.stableProfileId }) return null
            Profile(fresh(), proof.stableProfileId).also { profiles[hostProfile] = it }
        }
        val state = State(Document(), proof, partition)
        try {
            bridge.openDocument(session, partition.key, state.frame, state.document, proof.url, proof.isMainFrame, false)
        } catch (_: RuntimeExecutionFailure) {
            return null
        }
        documents[frame] = state
        handles[state.handle] = state
        return state.handle
    }

    @Synchronized
    fun phase(document: Document, timing: RunAt): ExecutionPhase? {
        val state = current(document) ?: return null
        if (timing !in allowedTimings) return null
        val verifiedTiming = try { source.isAtPhase(state.evidence, timing) } catch (_: Exception) { false }
        if (!verifiedTiming) return null
        val phase = try {
            bridge.phase(session, state.profile.key, state.frame, state.document, timing.wireName)
        } catch (_: RuntimeExecutionFailure) {
            revoke(state)
            return null
        }
        for (batch in phase.batches) {
            state.planned[batch.endpoint] = InstallationRef(
                ExtensionInstallation(batch.extensionId, batch.installationId), batch.generation,
            )
        }
        return phase
    }

    @Synchronized
    fun bind(document: Document, endpoint: String): Realm? {
        val state = current(document) ?: return null
        val installation = state.planned[endpoint] ?: return null
        val evidence = observeContext(state, installation)
        val previous = realms.entries.firstOrNull { it.value.state === state && it.value.endpoint == endpoint }
        if (previous != null) {
            if (evidence != null && previous.value.evidence == evidence) return previous.key
            revoke(state)
            return null
        }
        if (evidence == null || realms.values.any { it.evidence.context == evidence.context }) return null
        val token = fresh()
        if (!bridge.bind(endpoint, token)) return null
        return Realm().also { realms[it] = Binding(state, evidence, endpoint, token) }
    }

    /** [sender] comes from the authenticated browser event envelope, never the JS request. */
    @Synchronized
    fun dispatch(realm: Realm, sender: BrowserContextEvidence, request: String): ExecutionReply? {
        val binding = realms[realm]?.takeIf { it.evidence == sender } ?: return null
        if (!verifyBinding(binding)) return null
        val reply = bridge.dispatch(binding.endpoint, binding.context, request)
        // Runtime events can target other tabs whose lifecycle callbacks have not arrived yet.
        // Snapshot recipients before verification: a failed proof revokes the whole document.
        val requested = reply.events.mapTo(hashSetOf()) { it.endpoint }
        val recipients = realms.values.filter { it !== binding && it.endpoint in requested }.filter(::verifyBinding)
        if (!verifyBinding(binding)) return null
        val liveEndpoints = recipients.filter { handles[it.state.handle] === it.state }
            .mapTo(hashSetOf(binding.endpoint)) { it.endpoint }
        return reply.copy(events = reply.events.filter { it.endpoint in liveEndpoints })
    }

    @Synchronized
    fun listenForMessages(realm: Realm, sender: BrowserContextEvidence, enabled: Boolean): Boolean =
        withCurrentBinding(realm, sender) { bridge.listenForMessages(it.endpoint, it.context, enabled) } ?: false

    @Synchronized
    fun sendMessage(realm: Realm, sender: BrowserContextEvidence, request: String): ExecutionMessageSend? =
        withCurrentBinding(realm, sender) { bridge.sendMessage(it.endpoint, it.context, request) }

    @Synchronized
    fun respondToMessage(
        realm: Realm,
        sender: BrowserContextEvidence,
        requestToken: String,
        response: String,
    ): Boolean = withCurrentBinding(realm, sender) {
        bridge.respondToMessage(it.endpoint, it.context, requestToken, response)
    } ?: false

    @Synchronized
    fun messageWithoutResponse(realm: Realm, sender: BrowserContextEvidence, requestToken: String): Boolean =
        withCurrentBinding(realm, sender) { bridge.messageWithoutResponse(it.endpoint, it.context, requestToken) } ?: false

    /** A stale or unrelated world cannot consume the current endpoint's queued deliveries. */
    @Synchronized
    fun drainEvents(realm: Realm, sender: BrowserContextEvidence): List<ExecutionEvent> =
        withCurrentBinding(realm, sender) { bridge.drainEvents(it.endpoint, it.context) }.orEmpty()

    private fun <T> withCurrentBinding(realm: Realm, sender: BrowserContextEvidence, action: (Binding) -> T): T? {
        val binding = realms[realm]?.takeIf { it.evidence == sender } ?: return null
        if (!verifyBinding(binding)) return null
        val result = action(binding)
        return result.takeIf { verifyBinding(binding) }
    }

    private fun verifyBinding(binding: Binding): Boolean {
        val state = current(binding.state.handle) ?: return false
        if (observeContext(state, binding.evidence.installation) == binding.evidence) return true
        revoke(state)
        return false
    }

    /** The source must cease returning the invalidated document before publishing this event. */
    @Synchronized
    fun invalidateFrame(frame: HostFrameKey) {
        documents[frame]?.let(::revoke)
    }

    @Synchronized
    fun invalidateContents(contents: HostContentsKey) {
        documents.values.filter { it.evidence.document.frame.contents == contents }.forEach(::revoke)
    }

    /** Invalidate an individual target attachment, e.g. after an OOPIF detaches. */
    @Synchronized
    fun invalidateTarget(attachment: BrowserTargetSession) {
        documents.values.filter { it.evidence.targetSession == attachment }.forEach(::revoke)
    }

    /** Ends this authority permanently on transport loss or browser process exit. */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        bridge.close()
        documents.clear()
        handles.clear()
        realms.clear()
        profiles.clear()
    }

    private fun current(handle: Document): State? {
        val state = handles[handle] ?: return null
        if (observe(state.evidence.document.frame) == state.evidence) return state
        revoke(state)
        return null
    }

    private fun observe(frame: HostFrameKey): BrowserDocumentEvidence? {
        val profile = frame.contents.tab.profile
        if (profile.browser != browser || profile.offTheRecord) return null
        val proof = try { source.activeDocument(frame) } catch (_: Exception) { null } ?: return null
        return proof.takeIf {
            it.document.frame == frame && it.targetSession.connection == connection &&
                (it.isMainFrame || nestedFramesVerified)
        }
    }

    private fun observeContext(state: State, installation: InstallationRef): BrowserContextEvidence? {
        val proof = state.evidence
        val context = try { source.isolatedContext(proof.document.frame, installation) } catch (_: Exception) { null }
            ?: return null
        return context.takeIf {
            it.documentMatches(proof) && it.installation == installation && it.world == World.ISOLATED
        }
    }

    private fun BrowserContextEvidence.documentMatches(proof: BrowserDocumentEvidence): Boolean =
        context.document == proof.document && context.connection == connection &&
            targetSession == proof.targetSession && frameId == proof.frameId && activation == proof.activation

    private fun revoke(state: State) {
        documents.remove(state.evidence.document.frame)
        handles.remove(state.handle)
        realms.entries.removeAll { it.value.state === state }
        bridge.closeDocument(session, state.profile.key, state.frame, state.document)
    }

    companion object {
        val IDENTITY_REQUIREMENTS = listOf(
            HostCapability.TAB_LIFECYCLE, HostCapability.TARGET_IDENTITY, HostCapability.PROFILE_IDENTITY,
            HostCapability.DOCUMENT_IDENTITY, HostCapability.FRAME_LIFECYCLE, HostCapability.ISOLATED_WORLD,
            HostCapability.CONTENT_SCRIPT, HostCapability.RUNTIME_MESSAGING,
        ).map { CapabilityRequirement(it, "ordinary_tab.identity") }
        val NESTED_FRAME_REQUIREMENT = CapabilityRequirement(HostCapability.FRAME_LIFECYCLE, "nested_frame.identity")
        private const val MAX_DOCUMENTS = 128
        private const val MAX_PROFILES = 32
        private fun fresh(): String = UUID.randomUUID().toString()
    }
}
