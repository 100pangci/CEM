package dev.cem.manager

import dev.cem.contract.DocumentKey
import dev.cem.contract.FrameKey
import dev.cem.contract.ProfileKey
import dev.cem.contract.TransportSessionId
import dev.cem.contract.World
import dev.cem.runtime.ApiEvent
import dev.cem.runtime.ApiReply
import dev.cem.runtime.ExtensionRuntime
import dev.cem.runtime.RuntimeContext
import dev.cem.runtime.RuntimeDocument
import dev.cem.runtime.RuntimeEndpoint
import dev.cem.runtime.manifest.RunAt
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.IdentityHashMap
import java.util.UUID

internal data class ExecutionScript(val path: String, val text: String)

internal data class ExecutionBatch(
    val endpoint: String,
    val extensionId: String,
    val installationId: String,
    val generation: Long,
    val version: String,
    val manifestText: String,
    val storageAllowed: Boolean,
    val scripts: List<ExecutionScript>,
    val registeredMethods: List<String> = emptyList(),
    val apiSurfaceJson: String = "{}",
    val i18nSnapshotJson: String? = null,
    val deliveredEvents: List<String> = emptyList(),
)

internal data class ExecutionTimingGap(val extensionId: String, val scriptIndex: Int, val timing: String)
internal data class ExecutionPhase(val batches: List<ExecutionBatch>, val unavailable: List<ExecutionTimingGap>)
internal data class ExecutionEvent(val endpoint: String, val name: String, val arguments: String)
internal data class ExecutionReply(val wire: String, val events: List<ExecutionEvent>)

/** Host-visible result of a message request. [requestToken] is opaque and bound to one install. */
internal sealed interface ExecutionMessageSend {
    data class Queued(val requestToken: String) : ExecutionMessageSend
    data class Rejected(val code: String) : ExecutionMessageSend
}

internal sealed interface ExecutionPortOpen {
    data class Opened(val portToken: String) : ExecutionPortOpen
    data class Rejected(val code: String) : ExecutionPortOpen
}

/**
 * Narrow manager-side RPC facade. It never accepts paths, CDP methods, expressions or extension
 * identities from content scripts. The authenticated Chrome host supplies only browser observations
 * and opaque endpoint/context handles; ExtensionRuntime remains the authority for matching, grants,
 * storage and revocation.
 */
internal class RuntimeExecutionBridge(
    private val runtime: ExtensionRuntime,
    private val stableProfileId: (ProfileKey) -> UUID,
) : AutoCloseable {
    private data class DocumentId(
        val session: TransportSessionId,
        val profile: ProfileKey,
        val frame: FrameKey,
        val document: DocumentKey,
    )
    private data class ActiveDocument(val id: DocumentId, val handle: RuntimeDocument, val url: String, val mainFrame: Boolean)
    private class ActiveEndpoint(val token: String, val document: ActiveDocument, val endpoint: RuntimeEndpoint) {
        var contextToken: String? = null
        var context: RuntimeContext? = null
    }

    private val documents = linkedMapOf<DocumentId, ActiveDocument>()
    private val endpoints = linkedMapOf<String, ActiveEndpoint>()
    private val endpointsByRuntime = IdentityHashMap<RuntimeEndpoint, ActiveEndpoint>()
    private var closed = false

    @Synchronized
    fun openDocument(
        sessionValue: String,
        profileValue: String,
        frameValue: String,
        documentValue: String,
        url: String,
        isMainFrame: Boolean,
        offTheRecord: Boolean,
    ) {
        checkOpen()
        val session = TransportSessionId(sessionValue)
        val profile = ProfileKey(profileValue, incognito = offTheRecord)
        val frame = FrameKey(frameValue)
        val document = DocumentKey(documentValue)
        if (offTheRecord) throw RuntimeExecutionFailure("PROFILE_UNSUPPORTED")
        if (!isSupportedUrl(url)) throw RuntimeExecutionFailure("DOCUMENT_UNSUPPORTED")

        val id = DocumentId(session, profile, frame, document)
        val existing = documents[id]
        if (existing != null) {
            if (existing.url == url && existing.mainFrame == isMainFrame) return
            closeDocumentLocked(existing)
            throw RuntimeExecutionFailure("DOCUMENT_ID_REUSED")
        }
        documents.values.filter {
            it.id.session == session && it.id.profile == profile && it.id.frame == frame
        }.toList().forEach(::closeDocumentLocked)
        if (documents.size >= MAX_DOCUMENTS) throw RuntimeExecutionFailure("DOCUMENT_LIMIT")

        val observation = dev.cem.runtime.DocumentObservation(
            session = session,
            profile = profile,
            frame = frame,
            document = document,
            stableProfileId = stableProfileId(profile),
            url = url,
            isMainFrame = isMainFrame,
        )
        val handle = runtime.openDocument(observation) ?: throw RuntimeExecutionFailure("DOCUMENT_UNSUPPORTED")
        documents[id] = ActiveDocument(id, handle, url, isMainFrame)
    }

    @Synchronized
    fun phase(
        sessionValue: String,
        profileValue: String,
        frameValue: String,
        documentValue: String,
        timingValue: String,
    ): ExecutionPhase {
        checkOpen()
        val timing = RunAt.fromWireName(timingValue) ?: throw RuntimeExecutionFailure("IPC_SCHEMA")
        val id = DocumentId(
            TransportSessionId(sessionValue),
            ProfileKey(profileValue),
            FrameKey(frameValue),
            DocumentKey(documentValue),
        )
        val document = documents[id] ?: throw RuntimeExecutionFailure("DOCUMENT_UNKNOWN")
        val result = try {
            runtime.phase(document.handle, timing, MAX_PHASE_BYTES.toLong())
        } catch (error: IOException) {
            closeDocumentLocked(document)
            throw error
        }
        val timingGaps = result.unavailable.map {
            ExecutionTimingGap(it.extensionId, it.scriptIndex, it.timing.wireName)
        }
        val batches = mutableListOf<ExecutionBatch>()
        var payloadBytes = 0
        for (batch in result.batches) {
            val metadata = runtime.metadata(batch.endpoint) ?: continue
            val scripts = batch.files.map { source ->
                payloadBytes += source.path.toByteArray(StandardCharsets.UTF_8).size
                payloadBytes += source.text.toByteArray(StandardCharsets.UTF_8).size
                ExecutionScript(source.path, source.text)
            }
            payloadBytes += metadata.manifestText.toByteArray(StandardCharsets.UTF_8).size
            val apiSurfaceJson = metadata.apiSurface.toString()
            val i18nSnapshotJson = metadata.i18nSnapshot?.toString()
            payloadBytes += apiSurfaceJson.toByteArray(StandardCharsets.UTF_8).size
            payloadBytes += i18nSnapshotJson?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0
            if (payloadBytes > MAX_PHASE_BYTES) {
                closeDocumentLocked(document)
                throw RuntimeExecutionFailure("SCRIPT_TRANSFER_LIMIT")
            }
            var endpoint = endpointsByRuntime[batch.endpoint]
            if (endpoint == null) {
                if (endpoints.size >= MAX_ENDPOINTS) {
                    closeDocumentLocked(document)
                    throw RuntimeExecutionFailure("ENDPOINT_LIMIT")
                }
                val token = newEndpointToken()
                endpoint = ActiveEndpoint(token, document, batch.endpoint)
                endpoints[token] = endpoint
                endpointsByRuntime[batch.endpoint] = endpoint
            } else if (endpoint.document !== document) {
                closeDocumentLocked(document)
                throw RuntimeExecutionFailure("ENDPOINT_SCOPE_MISMATCH")
            }
            batches += ExecutionBatch(
                endpoint = endpoint.token,
                extensionId = metadata.id,
                installationId = metadata.installationId,
                generation = metadata.generation,
                version = metadata.version,
                manifestText = metadata.manifestText,
                storageAllowed = metadata.storageAllowed,
                scripts = scripts,
                registeredMethods = metadata.registeredMethods.sorted(),
                apiSurfaceJson = apiSurfaceJson,
                i18nSnapshotJson = i18nSnapshotJson,
                deliveredEvents = metadata.deliveredEvents.sorted(),
            )
        }
        return ExecutionPhase(batches, timingGaps)
    }

    @Synchronized
    fun bind(endpointToken: String, contextToken: String): Boolean {
        checkOpen()
        val active = endpoints[endpointToken] ?: return false
        val contextId = parseUuid(contextToken) ?: return false
        val context = RuntimeContext(
            session = active.document.id.session,
            profile = active.document.id.profile,
            frame = active.document.id.frame,
            document = active.document.id.document,
            instance = contextId,
        )
        val previousToken = active.contextToken
        if (previousToken != null && previousToken != contextToken) return false
        if (!runtime.bind(active.endpoint, context, World.ISOLATED)) return false
        active.contextToken = contextToken
        active.context = context
        return true
    }

    @Synchronized
    fun dispatch(endpointToken: String, contextToken: String, rawRequest: String): ExecutionReply {
        checkOpen()
        val active = requireActive(endpointToken, contextToken)
        val context = active.context ?: throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        val reply: ApiReply = runtime.dispatch(active.endpoint, context, World.ISOLATED, rawRequest)
        return ExecutionReply(reply.wire.toString(), toExecutionEvents(reply.events))
    }

    /**
     * Drains asynchronous runtime deliveries for one bound endpoint: message responses, incoming
     * `runtime.onMessage` events and Port events. The host polls this on its event loop.
     */
    @Synchronized
    fun drainEvents(endpointToken: String, contextToken: String): List<ExecutionEvent> {
        checkOpen()
        val active = requireActive(endpointToken, contextToken)
        val context = active.context ?: throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        return toExecutionEvents(runtime.drainRuntimeEvents(active.endpoint, context, World.ISOLATED))
    }

    @Synchronized
    fun listenForMessages(endpointToken: String, contextToken: String, enabled: Boolean): Boolean {
        checkOpen()
        val active = requireActive(endpointToken, contextToken)
        val context = active.context ?: throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        return runtime.listenForMessages(active.endpoint, context, World.ISOLATED, enabled)
    }

    @Synchronized
    fun listenForPorts(endpointToken: String, contextToken: String, enabled: Boolean): Boolean {
        checkOpen()
        val active = requireActive(endpointToken, contextToken)
        val context = active.context ?: throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        return runtime.listenForPorts(active.endpoint, context, World.ISOLATED, enabled)
    }

    @Synchronized
    fun sendMessage(endpointToken: String, contextToken: String, request: String): ExecutionMessageSend {
        checkOpen()
        val active = requireActive(endpointToken, contextToken)
        val context = active.context ?: throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        return when (val result = runtime.sendMessage(active.endpoint, context, World.ISOLATED, request)) {
            is dev.cem.runtime.RuntimeMessageSend.Queued -> ExecutionMessageSend.Queued(result.requestToken)
            is dev.cem.runtime.RuntimeMessageSend.Rejected -> ExecutionMessageSend.Rejected(result.code)
        }
    }

    @Synchronized
    fun respondToMessage(
        endpointToken: String,
        contextToken: String,
        requestToken: String,
        response: String,
    ): Boolean {
        checkOpen()
        val active = requireActive(endpointToken, contextToken)
        val context = active.context ?: throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        return runtime.respondToMessage(active.endpoint, context, World.ISOLATED, requestToken, response)
    }

    @Synchronized
    fun messageWithoutResponse(endpointToken: String, contextToken: String, requestToken: String): Boolean {
        checkOpen()
        val active = requireActive(endpointToken, contextToken)
        val context = active.context ?: throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        return runtime.messageWithoutResponse(active.endpoint, context, World.ISOLATED, requestToken)
    }

    @Synchronized
    fun connectPort(
        originToken: String,
        contextToken: String,
        targetToken: String,
        name: String,
    ): ExecutionPortOpen {
        checkOpen()
        val origin = requireActive(originToken, contextToken)
        val context = origin.context ?: throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        val target = endpoints[targetToken] ?: throw RuntimeExecutionFailure("ENDPOINT_UNKNOWN")
        return when (
            val result = runtime.connectPort(origin.endpoint, context, World.ISOLATED, target.endpoint, name)
        ) {
            is dev.cem.runtime.RuntimePortOpen.Opened -> ExecutionPortOpen.Opened(result.portToken)
            is dev.cem.runtime.RuntimePortOpen.Rejected -> ExecutionPortOpen.Rejected(result.code)
        }
    }

    @Synchronized
    fun postPortMessage(
        endpointToken: String,
        contextToken: String,
        portToken: String,
        message: String,
    ): Boolean {
        checkOpen()
        val active = requireActive(endpointToken, contextToken)
        val context = active.context ?: throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        return runtime.postPortMessage(active.endpoint, context, World.ISOLATED, portToken, message)
    }

    @Synchronized
    fun disconnectPort(endpointToken: String, contextToken: String, portToken: String): Boolean {
        checkOpen()
        val active = requireActive(endpointToken, contextToken)
        val context = active.context ?: throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        return runtime.disconnectPort(active.endpoint, context, World.ISOLATED, portToken)
    }

    /**
     * Dispatches a host-observed browser event to the current background worker. Only the
     * extension id and host-authenticated profile cross this boundary; the runtime resolves the
     * installation generation itself and fails closed when no worker is registered.
     */
    @Synchronized
    fun backgroundEvent(extensionId: String, profileValue: String, name: String, payload: String): String {
        checkOpen()
        val profile = ProfileKey(profileValue)
        return when (
            val result = runtime.dispatchBackgroundEvent(
                extensionId,
                profile,
                dev.cem.runtime.worker.WorkerEvent(name, payload),
            )
        ) {
            is dev.cem.runtime.worker.WorkerDispatchResult.Accepted -> "ACCEPTED"
            is dev.cem.runtime.worker.WorkerDispatchResult.Rejected -> result.reason.name
        }
    }

    private fun requireActive(endpointToken: String, contextToken: String): ActiveEndpoint {
        val active = endpoints[endpointToken] ?: throw RuntimeExecutionFailure("ENDPOINT_UNKNOWN")
        if (active.contextToken != contextToken) throw RuntimeExecutionFailure("CONTEXT_UNKNOWN")
        return active
    }

    private fun toExecutionEvents(events: List<ApiEvent>): List<ExecutionEvent> = events.mapNotNull { event ->
        val target = endpointsByRuntime[event.destination] ?: return@mapNotNull null
        if (target.contextToken == null) return@mapNotNull null
        ExecutionEvent(target.token, event.name, event.arguments.toString())
    }

    @Synchronized
    fun closeDocument(sessionValue: String, profileValue: String, frameValue: String, documentValue: String) {
        val id = DocumentId(
            TransportSessionId(sessionValue),
            ProfileKey(profileValue),
            FrameKey(frameValue),
            DocumentKey(documentValue),
        )
        documents[id]?.let(::closeDocumentLocked)
    }

    @Synchronized
    fun closeSession(sessionValue: String) {
        val session = TransportSessionId(sessionValue)
        documents.values.filter { it.id.session == session }.toList().forEach(::closeDocumentLocked)
        runtime.closeSession(session)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        val sessions = documents.keys.map { it.session }.toSet()
        documents.values.toList().forEach(::closeDocumentLocked)
        sessions.forEach(runtime::closeSession)
        endpoints.clear()
        endpointsByRuntime.clear()
        closed = true
    }

    private fun closeDocumentLocked(document: ActiveDocument) {
        if (documents.remove(document.id) !== document) return
        endpoints.values.filter { it.document === document }.toList().forEach { endpoint ->
            endpoints.remove(endpoint.token)
            endpointsByRuntime.remove(endpoint.endpoint)
        }
        runtime.closeDocument(document.handle)
    }

    private fun newEndpointToken(): String {
        repeat(MAX_TOKEN_ATTEMPTS) {
            val candidate = UUID.randomUUID().toString()
            if (candidate !in endpoints) return candidate
        }
        throw RuntimeExecutionFailure("TOKEN_UNAVAILABLE")
    }

    private fun checkOpen() {
        if (closed) throw RuntimeExecutionFailure("EXECUTION_CLOSED")
    }

    private fun isSupportedUrl(value: String): Boolean = try {
        if (value.length !in 1..MAX_URL_CHARS) return false
        val uri = URI(value)
        uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null
    } catch (_: Exception) {
        false
    }

    private fun parseUuid(value: String): UUID? = try {
        if (value.length != 36) null else UUID.fromString(value).takeIf { it.toString() == value }
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val MAX_DOCUMENTS = 128
        const val MAX_ENDPOINTS = 256
        const val MAX_PHASE_BYTES = 256 * 1024
        const val MAX_URL_CHARS = 8_192
        const val MAX_TOKEN_ATTEMPTS = 8
    }
}

internal class RuntimeExecutionFailure(val code: String) : IOException(code)
