package dev.cem.runtime

import dev.cem.contract.DocumentKey
import dev.cem.contract.ExecutionScope
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.FrameKey
import dev.cem.contract.InstallationRef
import dev.cem.bridge.rpc.HostContextTable
import dev.cem.bridge.rpc.HostIngress
import dev.cem.bridge.rpc.LeaseBinding
import dev.cem.bridge.rpc.LeaseGrant
import dev.cem.bridge.rpc.LeaseHandle
import dev.cem.contract.ProfileKey
import dev.cem.bridge.rpc.RpcPermissionGate
import dev.cem.contract.TransportSessionId
import dev.cem.contract.World
import dev.cem.network.dnr.DnrServiceResult
import dev.cem.runtime.api.ApiDispatcher
import dev.cem.runtime.api.ApiFailureException
import dev.cem.runtime.api.ApiResult
import dev.cem.runtime.api.ExtensionApiCaller
import dev.cem.runtime.api.RuntimeApiModule
import dev.cem.runtime.event.EventRouter
import dev.cem.runtime.event.EventTarget
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.manifest.ContentScriptMatcher
import dev.cem.runtime.manifest.ExtensionManifest
import dev.cem.runtime.manifest.RunAt
import dev.cem.runtime.messaging.MessageService
import dev.cem.runtime.permissions.PermissionManager
import dev.cem.runtime.platform.WorkerPlatform
import dev.cem.runtime.resource.ResourceManager
import dev.cem.runtime.resource.resourceSnapshot
import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.storage.StorageArea
import dev.cem.runtime.storage.StoragePartition
import dev.cem.runtime.storage.StorageQuotaExceededException
import dev.cem.runtime.storage.StorageService
import dev.cem.runtime.scripting.UserScriptsResult
import dev.cem.runtime.worker.ScheduledTask
import dev.cem.runtime.worker.WorkerApiBridge
import dev.cem.runtime.worker.WorkerApiLimits
import dev.cem.runtime.worker.WorkerDispatchRejection
import dev.cem.runtime.worker.WorkerDispatchResult
import dev.cem.runtime.worker.WorkerEvent
import dev.cem.runtime.worker.WorkerRegistration
import dev.cem.runtime.worker.WorkerSnapshot
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Only trusted hosts construct observations. The stable partition is not a browser session ID. */
internal data class DocumentObservation(
    val session: TransportSessionId,
    val profile: ProfileKey,
    val frame: FrameKey,
    val document: DocumentKey,
    val stableProfileId: UUID,
    val url: String,
    val isMainFrame: Boolean,
)

internal class RuntimeDocument
internal class RuntimeEndpoint

/** In-process capability held by a trusted page or worker adapter, not a wire credential. */
internal class TrustedExtensionContext internal constructor(
    val endpoint: RuntimeEndpoint,
    val context: RuntimeContext,
)

/** A trusted adapter assigns one key to each execution context in its session. Not a wire field. */
internal data class RuntimeContext(
    val session: TransportSessionId,
    val profile: ProfileKey,
    val frame: FrameKey,
    val document: DocumentKey,
    val instance: UUID,
) {
    val uniqueInSession: Pair<TransportSessionId, UUID> get() = session to instance
}

internal data class ScriptBatch(val endpoint: RuntimeEndpoint, val files: List<ScriptSource>)
internal data class ScriptSource(val path: String, val text: String)
internal data class TimingUnavailable(val extensionId: String, val scriptIndex: Int, val timing: RunAt)
internal data class ScheduleResult(
    val batches: List<ScriptBatch> = emptyList(),
    val unavailable: List<TimingUnavailable> = emptyList(),
)

internal data class ApiMetadata(
    val id: String,
    val installationId: String,
    val generation: Long,
    val version: String,
    val manifestText: String,
    val storageAllowed: Boolean,
    /**
     * Host-trusted list of dispatcher routes that are actually registered and permitted for this
     * installation. Page JavaScript must not invent a method merely because its schema exists.
     */
    val registeredMethods: Set<String> = emptySet(),
    /** JSON description of registered methods, callable methods and events for content-api.js. */
    val apiSurface: JsonObject = JsonObject(emptyMap()),
    /** Bounded, installation-bound catalog for synchronous chrome.i18n bindings. */
    val i18nSnapshot: JsonObject? = null,
    /** Event names this runtime may currently deliver to the endpoint. */
    val deliveredEvents: Set<String> = emptySet(),
)
internal data class ApiEvent(val destination: RuntimeEndpoint, val name: String, val arguments: JsonArray)
internal data class ApiReply(val wire: JsonObject, val events: List<ApiEvent> = emptyList())

/** Result of a host-requested `runtime.sendMessage` dispatch. */
internal sealed interface RuntimeMessageSend {
    /** The message was queued for every current listener; the reply arrives as an event. */
    data class Queued(val requestToken: String) : RuntimeMessageSend
    data class Rejected(val code: String) : RuntimeMessageSend
}

/** Result of opening a point-to-point Port between two bound extension contexts. */
internal sealed interface RuntimePortOpen {
    data class Opened(val portToken: String) : RuntimePortOpen
    data class Rejected(val code: String) : RuntimePortOpen
}

/**
 * Single-owner extension runtime. This class has no browser hooks, sockets, or process access.
 * A host must vouch for each document, isolated execution context, endpoint and exact phase.
 * Nothing in runtime payloads can select a profile, extension, frame, document or endpoint.
 */
internal class ExtensionRuntime(
    private val registry: InstallationStore,
    storage: LocalStorage,
    verifiedTimings: Set<RunAt>,
    private val contexts: HostContextTable = HostContextTable(),
    private val platform: WorkerPlatform = WorkerPlatform(),
    private val apis: RuntimeApiModule = RuntimeApiModule(StorageService(storage)),
) : AutoCloseable, WorkerApiBridge {
    private val timings = verifiedTimings.toSet()
    private val gate = RpcPermissionGate(contexts)
    private val permissions = PermissionManager()
    private val dispatcher = ApiDispatcher(
        apis.routes(),
        contextAllows = apis::contextAllows,
        hasGrant = ::hasGrant,
    )
    private val installed = registry.summarize { extension ->
        apis.synchronizeDnr(extension)
        extension.runtimeRevision()
    }.associateByTo(linkedMapOf()) { it.identity.extensionId }
    private val documents = linkedMapOf<RuntimeDocument, ActiveDocument>()
    private val endpoints = linkedMapOf<RuntimeEndpoint, ActiveEndpoint>()
    private val boundContexts = hashSetOf<Pair<TransportSessionId, UUID>>()
    private val resources = ResourceManager(
        catalog = { _, id -> try { registry.get(id).resourceSnapshot() } catch (_: IOException) { null } },
        liveExtension = { scope -> endpoints.any { (endpoint, active) -> active.scope == scope && isLive(endpoint) } },
        liveWebDocument = { false }, // A regular web principal requires an independent trusted adapter.
    )
    private val events = EventRouter()
    private val messages = MessageService(platform.nowMillis, ::isAuthorizedScope)
    private val messageEndpoints = LinkedHashMap<RuntimeEndpoint, MessageService.Endpoint>()
    private val requestsByToken = HashMap<String, RequestToken>()
    private val portsByToken = HashMap<String, PortToken>()
    private val sessionProfiles = LinkedHashMap<TransportSessionId, MutableMap<ProfileKey, UUID>>()
    private val observedProfiles = linkedSetOf<ProfileKey>()
    private var alarmTask: ScheduledTask? = null
    private var alarmTime: Long? = null
    private var alarmTicket = 0L
    private var closed = false

    init {
        platform.bindApiBridge(this)
        installed.values.filter { it.enabled }.forEach { check(contexts.registerInstallation(it.identity)) }
    }

    @Synchronized
    fun installZip(input: InputStream, permissions: Set<String> = emptySet(), updateId: String? = null): InstalledExtension {
        check(!closed)
        return replace(registry.installZip(input, permissions, updateId))
    }

    @Synchronized
    fun installUnpacked(directory: Path, permissions: Set<String> = emptySet(), updateId: String? = null): InstalledExtension {
        check(!closed)
        return replace(registry.installUnpacked(directory, permissions, updateId))
    }

    @Synchronized
    fun restoreInstallations(input: InputStream): List<InstalledExtension> {
        check(!closed)
        return registry.restoreFrom(input).map(::replace)
    }

    fun registeredApiMethods(): Set<String> = dispatcher.registeredMethods()

    /** Commit precisely the package already previewed by the management owner. */
    @Synchronized
    fun installPrepared(prepared: InstallationStore.Prepared, grants: Set<String>, updateId: String?): InstalledExtension {
        check(!closed)
        return replace(registry.installPrepared(prepared, grants, updateId))
    }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean): InstalledExtension {
        check(!closed)
        return replace(registry.setEnabled(id, enabled))
    }

    /** Permission edits revoke the old endpoint authority; current documents are not replayed. */
    @Synchronized
    fun setGrantedPermissions(id: String, grants: Set<String>): InstalledExtension {
        check(!closed)
        return replace(registry.setGrantedPermissions(id, grants))
    }

    /** Convenience for the management UI: removes only the executable `storage` grant. */
    @Synchronized
    fun revokeStorage(id: String): InstalledExtension {
        check(!closed)
        val previous = registry.get(id)
        if ("storage" !in previous.grantedPermissions) return previous
        return replace(registry.setGrantedPermissions(id, previous.grantedPermissions - "storage"))
    }

    @Synchronized
    fun uninstall(id: String) {
        // Revoke first. On cleanup failure the installation stays disabled and removal can be retried.
        setEnabled(id, false)
        apis.storage.purgeExtension(id)
        when (val result = apis.userScripts?.purge(id)) {
            null, is UserScriptsResult.Success -> Unit
            is UserScriptsResult.Failure -> throw IOException("userScripts state could not be removed: ${result.message}")
        }
        when (val result = apis.purgeDnr(id)) {
            null, is DnrServiceResult.Success -> Unit
            is DnrServiceResult.Failure -> throw IOException("declarativeNetRequest state could not be removed: ${result.message}")
        }
        registry.uninstall(id)
        installed.remove(id)
    }

    @Synchronized
    fun openDocument(observation: DocumentObservation): RuntimeDocument? {
        if (closed || observation.profile.incognito || observation.url.length > MAX_URL_CHARS) return null
        if (profileConflict(observation.session, observation.profile, observation.stableProfileId)) return null
        val sameFrame = documents.entries.firstOrNull { (_, active) ->
            val other = active.observation
            other.session == observation.session && other.profile == observation.profile && other.frame == observation.frame
        }
        if (sameFrame != null) {
            if (sameFrame.value.observation.document == observation.document) {
                val previous = sameFrame.value.observation
                if (previous == observation.copy(url = previous.url) &&
                    previous.url.substringBefore('#') == observation.url.substringBefore('#')
                ) return sameFrame.key
                closeDocument(sameFrame.key)
                return null
            }
            closeDocument(sameFrame.key)
        }
        if (documents.size >= MAX_DOCUMENTS) return null
        return RuntimeDocument().also { handle ->
            documents[handle] = ActiveDocument(observation, installed.values.filter { it.enabled }.map { it.identity })
            observeProfile(observation.session, observation.profile, observation.stableProfileId)
        }
    }

    /** No catch-up: a missed start/end is never run as part of a later phase. */
    @Synchronized
    fun phase(document: RuntimeDocument, phase: RunAt, maxScriptBytes: Long = MAX_PHASE_SCRIPT_BYTES): ScheduleResult {
        require(maxScriptBytes in 1..MAX_PHASE_SCRIPT_BYTES)
        var remaining = maxScriptBytes
        val active = documents[document] ?: return ScheduleResult()
        if (phase.ordinal <= active.latestPhase) return ScheduleResult()
        active.latestPhase = phase.ordinal
        val (batches, unavailable) = Pair(mutableListOf<ScriptBatch>(), mutableListOf<TimingUnavailable>())
        for (identity in active.eligible.toList()) {
            val extension = installed[identity.extensionId]?.takeIf { it.enabled && it.identity == identity } ?: continue
            val observation = active.observation
            val matched = ContentScriptMatcher.matchingScripts(extension.manifest, observation.url, observation.isMainFrame)
            val paths = mutableListOf<String>()
            extension.manifest.contentScripts.forEachIndexed { index, script ->
                if (script.runAt != phase || script !in matched) return@forEachIndexed
                if (phase !in timings) unavailable += TimingUnavailable(identity.extensionId, index, phase)
                else paths += script.js
            }
            if (paths.isEmpty()) continue
            val snapshot = try {
                registry.get(identity.extensionId).takeIf {
                    it.identity == identity && it.generation == extension.generation && it.enabled
                }
            } catch (_: IOException) {
                null
            }
            if (snapshot == null) {
                revoke(identity)
                continue
            }
            val endpoint = active.endpoints[identity] ?: createEndpoint(active, extension)
            if (endpoint != null && available(endpoint)) {
                for (path in paths) {
                    val size = snapshot.resourceSize(path) ?: throw InstallException(InstallFailure.NOT_FOUND, "script resource is missing")
                    remaining -= size
                    if (remaining < 0) {
                        closeDocument(document)
                        throw InstallException(InstallFailure.LIMIT_EXCEEDED, "script phase exceeds its transfer budget")
                    }
                }
                batches += ScriptBatch(endpoint, paths.map { ScriptSource(it, snapshot.readText(it)) })
            }
        }
        return ScheduleResult(batches, unavailable)
    }

    @Synchronized
    fun closeDocument(document: RuntimeDocument) {
        val active = documents.remove(document) ?: return
        val observation = active.observation
        permissions.revokeDocument(observation.session, observation.profile, observation.frame, observation.document)
        active.endpoints.values.forEach(::dropEndpoint)
    }

    @Synchronized
    fun closeSession(session: TransportSessionId) {
        documents.filterValues { it.observation.session == session }.keys.toList().forEach(::closeDocument)
        endpoints.filterValues { it.scope.session == session }.keys.toList().forEach(::dropEndpoint)
        permissions.revokeSession(session)
        contexts.revokeSession(session)
        releaseSessionProfiles(session)
    }

    /** Only called after a host proves an extension-owned realm, never for a content script. */
    @Synchronized
    fun openTrustedContext(
        installation: InstallationRef,
        context: RuntimeContext,
        stableProfileId: UUID,
    ): TrustedExtensionContext? {
        if (closed || context.profile.incognito || endpoints.size >= HostContextTable.DEFAULT_MAX_ACTIVE_LEASES) return null
        val revision = installed[installation.installation.extensionId]
            ?.takeIf { it.enabled && it.permissions.installation == installation } ?: return null
        if (profileConflict(context.session, context.profile, stableProfileId)) return null
        if (endpoints.values.any {
                val scope = it.scope
                scope.session == context.session && scope.profile == context.profile &&
                    scope.frame == context.frame && scope.document == context.document && scope.installation == installation
            }) return null
        val endpoint = createEndpoint(context.session, context.profile, context.frame, context.document, stableProfileId, revision, true)
        if (!bind(endpoint, context, World.ISOLATED)) {
            dropEndpoint(endpoint)
            return null
        }
        return TrustedExtensionContext(endpoint, context)
    }

    @Synchronized
    fun closeTrustedContext(handle: TrustedExtensionContext) {
        val active = endpoints[handle.endpoint] ?: return
        if (active.trustedContext && active.authority?.context == handle.context) dropEndpoint(handle.endpoint)
    }

    /** Called only after the adapter has identified the isolated execution context. */
    @Synchronized
    fun bind(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World): Boolean {
        val active = endpoints[endpoint] ?: return false
        val binding = active.binding
        if (world != World.ISOLATED || context.session != binding.session ||
            context.profile != binding.profile || context.frame != binding.frame || context.document != binding.document
        ) return false
        val previous = active.authority
        if (previous != null) return previous.context == context && isLive(endpoint)
        if (context.uniqueInSession in boundContexts) return false
        val grant = contexts.provision(active.binding, world, HostContextTable.DEFAULT_MAX_LEASE_TTL_MILLIS)
        if (grant !is LeaseGrant.Granted) return false
        active.authority = Authority(context, grant.lease)
        boundContexts.add(context.uniqueInSession)
        return true
    }

    @Synchronized
    fun isLive(endpoint: RuntimeEndpoint): Boolean = endpoints[endpoint]?.authority?.let {
        gate.canDeliver(it.lease.ingress(World.ISOLATED))
    } == true

    @Synchronized
    fun metadata(endpoint: RuntimeEndpoint): ApiMetadata? = endpoints[endpoint]?.takeIf { available(endpoint) }?.let {
        val methods = dispatcher.registeredMethods(it).filterTo(linkedSetOf()) { method ->
            method != "runtime.getURL" || it.extensionResourceBase != null
        }
        ApiMetadata(
            id = it.extension.identity.extensionId,
            installationId = it.extension.identity.installationId,
            generation = it.extension.generation,
            version = it.extension.manifest.version.text,
            manifestText = it.extension.manifestJson.toString(),
            storageAllowed = it.storageAllowed,
            registeredMethods = methods,
            apiSurface = dev.cem.runtime.api.JavaScriptApiSurface.describe(methods, deliveredEvents(it, methods)),
            i18nSnapshot = apis.i18n.snapshot(it),
            deliveredEvents = deliveredEvents(it, methods),
        )
    }

    @Synchronized
    fun dispatch(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World, rawRequest: String): ApiReply {
        val active = endpoints[endpoint] ?: return failure("INVALID_CONTEXT")
        val authority = active.authority?.takeIf { it.context == context } ?: return failure("INVALID_CONTEXT")
        return gate.withAuthorized(authority.lease.ingress(world), { failure(it.name) }) { binding ->
            if (binding.installation != active.extension.identity) failure("INVALID_CONTEXT")
            else handle(active, rawRequest)
        }
    }

    @Synchronized
    fun loadExtensionResource(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World, url: String): ResourceManager.Result {
        val active = endpoints[endpoint] ?: return ResourceManager.Result.Denied
        val authority = active.authority?.takeIf { it.context == context } ?: return ResourceManager.Result.Denied
        return gate.withAuthorized(authority.lease.ingress(world), { ResourceManager.Result.Denied }) { binding ->
            if (binding.installation != active.extension.identity) ResourceManager.Result.Denied
            else resources.load(ResourceManager.Requester.Extension(active.scope), url)
        }
    }

    /**
     * Registers or withdraws the caller's `runtime.onMessage` listener state.
     *
     * The host adapter must have bound this exact endpoint/context pair first. Listener state is
     * intentionally per endpoint, not per installation: navigation and context replacement detach
     * the old endpoint and therefore cannot keep delivering messages to dead script state.
     */
    @Synchronized
    fun listenForMessages(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World, enabled: Boolean): Boolean =
        withActive(endpoint, context, world, { false }) { active ->
            val peer = messagePeer(active) ?: return@withActive false
            messages.listen(peer, enabled)
        }

    /** Registers or withdraws the caller's `runtime.onConnect` listener state. */
    @Synchronized
    fun listenForPorts(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World, enabled: Boolean): Boolean =
        withActive(endpoint, context, world, { false }) { active ->
            val peer = messagePeer(active) ?: return@withActive false
            messages.listenForPorts(peer, enabled)
        }

    /**
     * Queues one `runtime.sendMessage` delivery for every live listener of the same installation
     * in the same browser session and profile. The returned token is an opaque request handle; the
     * eventual response is emitted as a later [drainRuntimeEvents] event.
     */
    @Synchronized
    fun sendMessage(
        endpoint: RuntimeEndpoint,
        context: RuntimeContext,
        world: World,
        rawRequest: String,
    ): RuntimeMessageSend = withActive(endpoint, context, world, { RuntimeMessageSend.Rejected(it) }) { active ->
        val peer = messagePeer(active) ?: return@withActive RuntimeMessageSend.Rejected("MESSAGE_UNAVAILABLE")
        when (val send = messages.send(peer, rawRequest)) {
            is MessageService.Send.Queued -> RuntimeMessageSend.Queued(
                requestToken(send.request, active.extension.permissions.installation),
            )
            is MessageService.Send.Rejected -> RuntimeMessageSend.Rejected(send.code)
        }
    }

    /** Responds to a delivered message request. Only the receiver that saw it may respond. */
    @Synchronized
    fun respondToMessage(
        endpoint: RuntimeEndpoint,
        context: RuntimeContext,
        world: World,
        requestToken: String,
        response: String,
    ): Boolean = withActive(endpoint, context, world, { false }) { active ->
        val peer = messageEndpoints[endpoint] ?: return@withActive false
        val request = resolveRequest(requestToken, active.extension.permissions.installation)
            ?: return@withActive false
        messages.respond(peer, request, response)
    }

    /** Reports that a receiver will not answer a delivered message request. */
    @Synchronized
    fun messageWithoutResponse(
        endpoint: RuntimeEndpoint,
        context: RuntimeContext,
        world: World,
        requestToken: String,
    ): Boolean = withActive(endpoint, context, world, { false }) { active ->
        val peer = messageEndpoints[endpoint] ?: return@withActive false
        val request = resolveRequest(requestToken, active.extension.permissions.installation)
            ?: return@withActive false
        messages.noResponse(peer, request)
    }

    /**
     * Opens a point-to-point Port between two already-bound endpoints of the same installations
     * in the same session/profile. The target endpoint handle is supplied by the trusted host; it
     * is never derived from a page-supplied extension id or URL.
     */
    @Synchronized
    fun connectPort(
        origin: RuntimeEndpoint,
        originContext: RuntimeContext,
        world: World,
        target: RuntimeEndpoint,
        name: String,
    ): RuntimePortOpen = withActive(origin, originContext, world, { RuntimePortOpen.Rejected(it) }) { source ->
        val targetActive = endpoints[target]?.takeIf { it.authority != null && isLive(target) }
            ?: return@withActive RuntimePortOpen.Rejected("ENDPOINT_UNKNOWN")
        if (targetActive.scope.installation != source.scope.installation ||
            targetActive.scope.session != source.scope.session ||
            targetActive.scope.profile != source.scope.profile
        ) return@withActive RuntimePortOpen.Rejected("INVALID_CONTEXT")
        val sourcePeer = messagePeer(source) ?: return@withActive RuntimePortOpen.Rejected("MESSAGE_UNAVAILABLE")
        val targetPeer = messagePeer(targetActive) ?: return@withActive RuntimePortOpen.Rejected("MESSAGE_UNAVAILABLE")
        val port = messages.openPort(sourcePeer, targetPeer, name)
            ?: return@withActive RuntimePortOpen.Rejected("PORT_REJECTED")
        RuntimePortOpen.Opened(portToken(port, source.extension.permissions.installation))
    }

    /** Posts one message on a Port opened by this installation. */
    @Synchronized
    fun postPortMessage(
        endpoint: RuntimeEndpoint,
        context: RuntimeContext,
        world: World,
        portToken: String,
        rawMessage: String,
    ): Boolean = withActive(endpoint, context, world, { false }) { active ->
        val peer = messageEndpoints[endpoint] ?: return@withActive false
        val port = resolvePort(portToken, active.extension.permissions.installation) ?: return@withActive false
        messages.post(peer, port, rawMessage)
    }

    /** Disconnects a Port opened by this installation. */
    @Synchronized
    fun disconnectPort(
        endpoint: RuntimeEndpoint,
        context: RuntimeContext,
        world: World,
        portToken: String,
    ): Boolean = withActive(endpoint, context, world, { false }) { active ->
        val peer = messageEndpoints[endpoint] ?: return@withActive false
        val port = resolvePort(portToken, active.extension.permissions.installation) ?: return@withActive false
        messages.disconnect(peer, port)
    }

    /**
     * Drains pending asynchronous deliveries (message responses, incoming messages, Port events)
     * for one bound endpoint. This is a non-charging read: host adapters may poll it frequently.
     */
    @Synchronized
    fun drainRuntimeEvents(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World): List<ApiEvent> {
        val active = liveActive(endpoint, context, world) ?: return emptyList()
        val deliveries = active.drainEvents()
        val peer = messageEndpoints[endpoint] ?: return deliveries
        return deliveries + messages.drain(peer).mapNotNull { deliveryEvent(active, it) }
    }

    /**
     * Routes one platform event to every live endpoint of the current installation revision.
     *
     * [permission], when present, is checked by the unified permission manager per endpoint. The
     * event is never routed to a different installation or to an older generation.
     */
    @Synchronized
    fun broadcastEvent(
        extensionId: String,
        name: String,
        arguments: JsonArray,
        permission: String?,
    ): List<ApiEvent> {
        if (closed) return emptyList()
        val revision = installed[extensionId]?.takeIf { it.enabled } ?: return emptyList()
        val targets = endpoints.entries.mapNotNull { (endpoint, active) ->
            if (active.extension.identity != revision.identity ||
                active.extension.generation != revision.generation
            ) null else eventTarget(endpoint, active)
        }
        return events.broadcast(name, arguments, permission, targets)
    }

    /**
     * Dispatches an event to the current background worker for one observed profile.
     *
     * The caller supplies only an extension id and a host-authenticated profile. The runtime
     * resolves the current installation generation itself and fails closed when the extension is
     * disabled, has no executable worker entry point, or the profile was never opened.
     */
    @Synchronized
    fun dispatchBackgroundEvent(
        extensionId: String,
        profile: ProfileKey,
        event: WorkerEvent,
    ): WorkerDispatchResult {
        if (closed) return WorkerDispatchResult.Rejected(WorkerDispatchRejection.MANAGER_CLOSED)
        val revision = installed[extensionId]?.takeIf { it.enabled && it.workerEntryPoint != null }
            ?: return WorkerDispatchResult.Rejected(WorkerDispatchRejection.NOT_REGISTERED)
        if (profile.incognito || profile !in observedProfiles) {
            return WorkerDispatchResult.Rejected(WorkerDispatchRejection.PROFILE_NOT_REGISTERED)
        }
        if (platform.requiresSourcePreparation()) {
            val snapshot = try {
                registry.get(extensionId).takeIf {
                    it.enabled && it.identity == revision.identity && it.generation == revision.generation
                }
            } catch (_: IOException) {
                null
            } ?: return WorkerDispatchResult.Rejected(WorkerDispatchRejection.NOT_REGISTERED)
            if (!platform.prepare(snapshot)) {
                return WorkerDispatchResult.Rejected(WorkerDispatchRejection.NOT_REGISTERED)
            }
        }
        return platform.dispatch(revision.permissions.installation, profile, event)
    }

    @Synchronized
    fun backgroundWorkerSnapshot(extensionId: String, profile: ProfileKey): WorkerSnapshot? {
        val revision = installed[extensionId]?.takeIf { it.enabled && it.workerEntryPoint != null }
            ?: return null
        return platform.snapshot(revision.permissions.installation, profile)
    }

    @Synchronized
    override fun describe(request: dev.cem.runtime.worker.WorkerLaunch): String {
        val caller = workerApiCaller(request) ?: return ""
        val methods = dispatcher.registeredMethods(caller).filter { it in WORKER_API_METHODS }
        val delivered = if (methods.any { it.startsWith("storage.") }) setOf("storage.onChanged") else emptySet()
        val surface = dev.cem.runtime.api.JavaScriptApiSurface.describe(methods, delivered)
        return JsonObject(surface + ("extensionId" to JsonPrimitive(caller.installation.installation.extensionId))).toString()
    }

    /** The isolated process supplies no installation, grant or profile fields in this request. */
    @Synchronized
    override fun dispatch(
        request: dev.cem.runtime.worker.WorkerLaunch,
        rawRequest: String,
    ): String {
        val caller = workerApiCaller(request) ?: return failure("INVALID_CONTEXT").wire.toString()
        if (rawRequest.toByteArray(Charsets.UTF_8).size > WorkerApiLimits.MAX_REQUEST_BYTES) {
            return failure("LIMIT_EXCEEDED").wire.toString()
        }
        val requestedMethod = try {
            (Json.parseToJsonElement(rawRequest) as? JsonObject)
                ?.get("method")?.let { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
        } catch (_: IllegalArgumentException) {
            null
        }
        if (requestedMethod != null && requestedMethod !in WORKER_API_METHODS) {
            return failure("API_UNAVAILABLE").wire.toString()
        }
        return handle(caller, rawRequest) { result -> workerStorageChanges(caller, result) }.wire.toString()
    }

    private fun workerApiCaller(request: dev.cem.runtime.worker.WorkerLaunch): WorkerApiCaller? {
        if (closed || request.profile.incognito || request.profile !in observedProfiles) return null
        val revision = installed[request.installation.installation.extensionId]
            ?.takeIf {
                it.enabled && it.identity == request.installation.installation &&
                    it.generation == request.installation.generation &&
                    it.permissions.installation == request.installation &&
                    it.workerEntryPoint == request.entryPoint
            } ?: return null
        // A ProfileKey must resolve to one host-verified persistent profile partition. Fail
        // closed if runtime state is inconsistent instead of borrowing another profile's first ID.
        val profileId = sessionProfiles.values.asSequence()
            .mapNotNull { it[request.profile] }
            .distinct()
            .singleOrNull() ?: return null
        val scope = ExecutionScope(
            session = TransportSessionId("worker-api:${request.installation.installation.installationId}"),
            profile = request.profile,
            frame = FrameKey("worker-api"),
            document = DocumentKey("worker-api"),
            installation = request.installation,
        )
        return WorkerApiCaller(
            scope = scope,
            storagePartition = StoragePartition(profileId, revision.identity.extensionId),
            manifestJson = revision.manifestJson,
        )
    }

    private fun workerStorageChanges(
        caller: WorkerApiCaller,
        result: ApiResult.StorageChanged,
    ): ApiReply {
        if (result.changes.isEmpty()) return success()
        // Storage is already committed. Notification failures or an oversized event must never
        // turn a successful storage mutation into a failed API reply.
        val area = StorageArea.fromWireName(result.areaName) ?: return success()
        val args = JsonArray(listOf(result.changes, JsonPrimitive(area.wireName)))
        try {
            val payload = args.toString()
            val targets = endpoints.entries.mapNotNull { (endpoint, active) ->
                if (active.storagePartition != caller.storagePartition ||
                    active.scope.installation != caller.installation ||
                    !apis.storage.allows(area, active.storagePartition, active.trustedContext)
                ) null else eventTarget(endpoint, active)
            }
            val deliveries = events.broadcast("storage.onChanged", args, "storage", targets)
            val weight = payload.length
            deliveries.forEach { delivery ->
                endpoints[delivery.destination]?.enqueue(delivery, weight, area)
            }
            if (payload.length <= WorkerApiLimits.MAX_EVENT_PAYLOAD_CHARS) {
                platform.dispatch(
                    caller.installation,
                    caller.scope.profile,
                    WorkerEvent("storage.onChanged", payload),
                )
            }
        } catch (_: Exception) {
            // Storage mutations are authoritative; event delivery is best effort.
        }
        return success()
    }

    /**
     * Abandons all host-session state without forgetting installed extensions or storage.
     *
     * The provider calls this when the authenticated Chrome binder dies. A later host session can
     * re-open documents and receive fresh leases; every old endpoint, message peer, tab grant and
     * worker realm is gone.
     */
    @Synchronized
    fun closeHostState() {
        if (closed) return
        sessionProfiles.keys.toList().forEach(::closeSession)
        documents.values.map { it.observation.session }.distinct().forEach(::closeSession)
        documents.clear()
        endpoints.keys.toList().forEach(::dropEndpoint)
        messageEndpoints.keys.toList().forEach { endpoint ->
            messageEndpoints.remove(endpoint)?.let(messages::detach)
        }
        observedProfiles.clear()
        sessionProfiles.clear()
        permissions.clear()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        documents.clear()
        endpoints.keys.toList().forEach(::dropEndpoint)
        messageEndpoints.keys.toList().forEach { endpoint ->
            messageEndpoints.remove(endpoint)?.let(messages::detach)
        }
        boundContexts.clear()
        permissions.clear()
        observedProfiles.clear()
        sessionProfiles.clear()
        requestsByToken.clear()
        portsByToken.clear()
        apis.storage.clearSessionData()
        apis.alarms.clearAllData()
        apis.userScripts?.close()
        alarmTask?.cancel()
        alarmTask = null
        installed.keys.toList().forEach(platform::invalidateExtension)
        platform.close()
        contexts.close()
    }

    private fun replace(extension: InstalledExtension): InstalledExtension {
        val previous = installed[extension.id]
        if (previous != null && previous.identity == extension.identity && previous.generation == extension.generation) {
            return extension
        }
        val revision = extension.runtimeRevision()
        installed[extension.id] = revision
        apis.synchronizeDnr(extension)
        if (previous != null) {
            platform.invalidateExtension(extension.id)
            permissions.revokeInstallation(previous.permissions.installation)
            revoke(previous.identity)
            messages.revoke(previous.permissions.installation)
            revokeMessageTokens(previous.permissions.installation)
            undeployWorker(previous.permissions.installation)
            apis.storage.clearExtensionSession(extension.id)
            apis.action.clearExtension(extension.id)
            apis.alarms.purgeExtension(extension.id)
            apis.contextMenus.clearExtension(extension.id)
            apis.i18n.invalidate(previous.permissions.installation)
            scheduleAlarms()
        }
        if (revision.enabled) {
            check(contexts.registerInstallation(extension.identity))
            deployWorker(revision)
        }
        return extension
    }

    // Retain parsed metadata only. A 64-entry registry must not retain 64 decompressed packages.
    private fun InstalledExtension.runtimeRevision(): Revision {
        val permissions = PermissionManager.Snapshot(InstallationRef(identity, generation), manifest.permissions, grantedPermissions)
        return Revision(
            identity, generation, enabled, manifest, manifestJson, permissions,
            workerEntryPoint = platform.entryPoint(this),
        )
    }

    private data class Revision(
        val identity: ExtensionInstallation,
        val generation: Long,
        val enabled: Boolean,
        val manifest: ExtensionManifest,
        val manifestJson: JsonObject,
        val permissions: PermissionManager.Snapshot,
        val workerEntryPoint: String?,
    )

    private fun revoke(identity: ExtensionInstallation) {
        contexts.unregisterInstallation(identity)
        for (document in documents.values) {
            document.eligible.remove(identity)
            document.endpoints.remove(identity)?.let(::dropEndpoint)
        }
        endpoints.filterValues { it.extension.identity == identity }.keys.toList().forEach(::dropEndpoint)
    }

    private fun profileConflict(session: TransportSessionId, profile: ProfileKey, partition: UUID): Boolean =
        sessionProfiles.any { (owner, profiles) ->
            profiles.any { (key, stable) ->
                (key == profile && stable != partition) || (owner == session && stable == partition && key != profile)
            }
        } || endpoints.values.any {
            (it.scope.profile == profile && it.storagePartition.profileId != partition) ||
                (it.scope.session == session && it.storagePartition.profileId == partition && it.scope.profile != profile)
        }

    private fun available(endpoint: RuntimeEndpoint): Boolean =
        endpoints[endpoint]?.let { it.authority == null || isLive(endpoint) } == true

    private fun dropEndpoint(endpoint: RuntimeEndpoint) {
        messageEndpoints.remove(endpoint)?.let(messages::detach)
        endpoints.remove(endpoint)?.authority?.let {
            boundContexts.remove(it.context.uniqueInSession)
            contexts.revokeLease(it.lease.leaseId)
        }
    }

    private fun createEndpoint(document: ActiveDocument, extension: Revision): RuntimeEndpoint? {
        if (endpoints.size >= HostContextTable.DEFAULT_MAX_ACTIVE_LEASES) return null
        val observation = document.observation
        return createEndpoint(
            observation.session, observation.profile, observation.frame, observation.document,
            observation.stableProfileId, extension, false,
        ).also { document.endpoints[extension.identity] = it }
    }

    private fun createEndpoint(
        session: TransportSessionId,
        profile: ProfileKey,
        frame: FrameKey,
        document: DocumentKey,
        stableProfileId: UUID,
        extension: Revision,
        trusted: Boolean,
    ): RuntimeEndpoint {
        val scope = ExecutionScope(session, profile, frame, document, extension.permissions.installation)
        val binding = LeaseBinding(session, frame, document, profile, extension.identity)
        return RuntimeEndpoint().also { endpoint ->
            endpoints[endpoint] = ActiveEndpoint(
                endpoint, binding, scope, extension, StoragePartition(stableProfileId, extension.identity.extensionId), trusted,
            )
        }
    }

    private fun handle(active: ActiveEndpoint, wire: String): ApiReply =
        handle(active, wire) { result -> changes(active, result) }

    private fun handle(
        caller: ExtensionApiCaller,
        wire: String,
        storageChanges: (ApiResult.StorageChanged) -> ApiReply,
    ): ApiReply = try {
        dispatcher.dispatch(caller, wire, { failure(it) }) { _, operation, args ->
            when (val result = operation.invoke(caller, args)) {
                is ApiResult.Value -> {
                    scheduleAlarms()
                    success(result.value)
                }
                is ApiResult.StorageChanged -> storageChanges(result)
            }
        }
    } catch (error: ApiFailureException) {
        failure(error.code)
    } catch (_: IllegalArgumentException) {
        failure("INVALID_ARGUMENTS")
    } catch (_: StorageQuotaExceededException) {
        failure("QUOTA_EXCEEDED")
    } catch (_: IOException) {
        failure("STORAGE_ERROR")
    }

    private fun scheduleAlarms() {
        val next = apis.alarms.nextScheduledTimeMillis()
        if (next == alarmTime) return
        alarmTask?.cancel()
        val ticket = ++alarmTicket
        alarmTime = next
        alarmTask = next?.let {
            val delay = (it - apis.alarms.nowMillis()).coerceIn(0L, MAX_ALARM_TIMER_DELAY_MS)
            platform.schedule(delay) { fireAlarms(ticket) }
        }
    }

    @Synchronized
    private fun fireAlarms(ticket: Long) {
        if (closed || ticket != alarmTicket) return
        alarmTime = null
        alarmTask = null
        try {
            for ((partition, alarm) in apis.alarms.poll()) {
                val revision = installed[partition.extensionId]?.takeIf { it.enabled && it.permissions.permitsApi("alarms") }
                    ?: continue
                val args = JsonArray(listOf(alarm.toJson()))
                val weight = args.toString().length
                for (target in endpoints.values) {
                    if (target.trustedContext && target.storagePartition == partition &&
                        target.scope.installation == revision.permissions.installation && isLive(target.endpoint)
                    ) target.enqueue(ApiEvent(target.endpoint, "alarms.onAlarm", args), weight)
                }
                val profiles = sessionProfiles.values.flatMap { byProfile ->
                    byProfile.filterValues { it == partition.profileId }.keys
                }.toSet()
                for (profile in profiles) dispatchBackgroundEvent(partition.extensionId, profile, WorkerEvent("alarms.onAlarm", args.toString()))
            }
        } finally {
            scheduleAlarms()
        }
    }

    private fun changes(source: ActiveEndpoint, result: ApiResult.StorageChanged): ApiReply {
        if (result.changes.isEmpty()) return success()
        val area = checkNotNull(StorageArea.fromWireName(result.areaName))
        val args = JsonArray(listOf(result.changes, JsonPrimitive(area.wireName)))
        val targets = endpoints.entries.mapNotNull { (endpoint, target) ->
            if (source.storagePartition != target.storagePartition ||
                source.scope.installation != target.scope.installation ||
                !apis.storage.allows(area, target.storagePartition, target.trustedContext)
            ) null else eventTarget(endpoint, target)
        }
        val deliveries = events.broadcast("storage.onChanged", args, "storage", targets)
        // Only endpoints owned by the sending host may be returned on its reply transport.
        // Other hosts pull the delivery from the exact destination endpoint.
        val weight by lazy { args.toString().length }
        val inline = deliveries.filter { delivery ->
            val target = endpoints[delivery.destination] ?: return@filter false
            if (!source.trustedContext && !target.trustedContext && target.scope.session == source.scope.session) true else {
                target.enqueue(delivery, weight, area)
                false
            }
        }
        return success().copy(events = inline)
    }

    private fun hasGrant(caller: ExtensionApiCaller, permission: String): Boolean {
        val revision = installed[caller.extensionId]?.takeIf { it.enabled } ?: return false
        return permissions.allowsApi(caller.scope, revision.permissions, permission)
    }

    private fun eventTarget(endpoint: RuntimeEndpoint, active: ActiveEndpoint): EventTarget =
        EventTarget(
            endpoint = endpoint,
            live = isLive(endpoint),
            permits = { permission ->
                permission == null || permissions.allowsApi(active.scope, active.extension.permissions, permission)
            },
        )

    private fun deliveredEvents(active: ActiveEndpoint, registeredMethods: Set<String>): Set<String> = buildSet {
        add("runtime.onMessage")
        add("runtime.onMessageResponse")
        add("runtime.onConnect")
        add("runtime.onPortMessage")
        add("runtime.onPortDisconnect")
        if (active.storageAllowed) add("storage.onChanged")
        if ("alarms.get" in registeredMethods) add("alarms.onAlarm")
    }

    private fun isAuthorizedScope(scope: ExecutionScope): Boolean {
        if (scope.profile.incognito) return false
        val revision = installed[scope.installation.installation.extensionId] ?: return false
        return revision.enabled &&
            revision.identity == scope.installation.installation &&
            revision.generation == scope.installation.generation
    }

    private fun <T : Any> withActive(
        endpoint: RuntimeEndpoint,
        context: RuntimeContext,
        world: World,
        rejected: (String) -> T,
        block: (ActiveEndpoint) -> T,
    ): T {
        val active = endpoints[endpoint] ?: return rejected("INVALID_CONTEXT")
        val authority = active.authority?.takeIf { it.context == context } ?: return rejected("INVALID_CONTEXT")
        return gate.withAuthorized(authority.lease.ingress(world), { rejected(it.name) }) { binding ->
            if (binding.installation != active.extension.identity) rejected("INVALID_CONTEXT") else block(active)
        }
    }

    private fun liveActive(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World): ActiveEndpoint? {
        val active = endpoints[endpoint] ?: return null
        val authority = active.authority?.takeIf { it.context == context } ?: return null
        return active.takeIf { gate.canDeliver(authority.lease.ingress(world)) }
    }

    private fun messagePeer(active: ActiveEndpoint): MessageService.Endpoint? =
        messageEndpoints[active.endpoint] ?: messages.attach(active.scope, active.storagePartition.profileId)?.also {
            messageEndpoints[active.endpoint] = it
        }

    private fun requestToken(request: MessageService.Request, installation: InstallationRef): String =
        request.token.also { requestsByToken[it] = RequestToken(request, installation) }

    private fun resolveRequest(token: String, installation: InstallationRef): MessageService.Request? =
        canonicalToken(token)?.let(requestsByToken::get)?.takeIf { it.installation == installation }?.request

    private fun portToken(port: MessageService.Port, installation: InstallationRef): String =
        port.token.also { portsByToken[it] = PortToken(port, installation) }

    private fun resolvePort(token: String, installation: InstallationRef): MessageService.Port? =
        canonicalToken(token)?.let(portsByToken::get)?.takeIf { it.installation == installation }?.port

    private fun canonicalToken(value: String): String? = try {
        if (value.length != 36) null else UUID.fromString(value).takeIf { it.toString() == value }?.toString()
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun revokeMessageTokens(installation: InstallationRef) {
        requestsByToken.entries.removeAll { it.value.installation == installation }
        portsByToken.entries.removeAll { it.value.installation == installation }
    }

    private fun deliveryEvent(active: ActiveEndpoint, delivery: MessageService.Delivery): ApiEvent? =
        when (delivery) {
            is MessageService.Delivery.Message -> {
                val message = jsonElement(delivery.json) ?: return null
                val token = requestsByToken[delivery.request.token]?.request?.token ?: return null
                ApiEvent(
                    active.endpoint,
                    EVENT_ON_MESSAGE,
                    JsonArray(listOf(message, senderJson(delivery.sender), JsonPrimitive(token))),
                )
            }
            is MessageService.Delivery.Response -> {
                val token = delivery.request.token
                if (requestsByToken.remove(token) == null) return null
                ApiEvent(
                    active.endpoint,
                    EVENT_MESSAGE_RESPONSE,
                    JsonArray(
                        listOf(
                            JsonPrimitive(token),
                            delivery.json?.let(::jsonElement) ?: JsonNull,
                            delivery.error?.let(::JsonPrimitive) ?: JsonNull,
                        ),
                    ),
                )
            }
            is MessageService.Delivery.Connected -> {
                val token = portsByToken[delivery.port.token]?.port?.token ?: return null
                ApiEvent(
                    active.endpoint,
                    EVENT_ON_CONNECT,
                    JsonArray(listOf(JsonPrimitive(token), JsonPrimitive(delivery.name), senderJson(delivery.sender))),
                )
            }
            is MessageService.Delivery.PortMessage -> {
                val token = portsByToken[delivery.port.token]?.port?.token ?: return null
                val message = jsonElement(delivery.json) ?: return null
                ApiEvent(active.endpoint, EVENT_PORT_MESSAGE, JsonArray(listOf(JsonPrimitive(token), message)))
            }
            is MessageService.Delivery.Disconnected -> {
                val token = delivery.port.token
                if (portsByToken.remove(token) == null) return null
                ApiEvent(active.endpoint, EVENT_PORT_DISCONNECT, JsonArray(listOf(JsonPrimitive(token))))
            }
        }

    private fun jsonElement(text: String): JsonElement? = try {
        Json.parseToJsonElement(text)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun senderJson(sender: MessageService.Sender): JsonObject = buildJsonObject {
        put("id", sender.extensionId)
        put("frameId", sender.frameId)
        put("documentId", sender.documentId)
    }

    private fun observeProfile(session: TransportSessionId, profile: ProfileKey, stableProfileId: UUID) {
        sessionProfiles.getOrPut(session) { linkedMapOf() }[profile] = stableProfileId
        if (observedProfiles.add(profile)) deployWorkers(profile)
    }

    private fun deployWorkers(profile: ProfileKey) {
        for (revision in installed.values) {
            val entry = revision.workerEntryPoint ?: continue
            if (!revision.enabled) continue
            platform.register(WorkerRegistration(revision.permissions.installation, profile, entry))
        }
    }

    private fun deployWorker(revision: Revision) {
        val entry = revision.workerEntryPoint ?: return
        if (!revision.enabled) return
        for (profile in observedProfiles) {
            platform.register(WorkerRegistration(revision.permissions.installation, profile, entry))
        }
    }

    private fun undeployWorker(installation: InstallationRef) {
        for (profile in observedProfiles) platform.unregister(installation, profile)
    }

    private fun releaseSessionProfiles(session: TransportSessionId) {
        val profiles = sessionProfiles.remove(session) ?: return
        for (profile in profiles.keys) {
            if (sessionProfiles.values.any { profile in it }) continue
            observedProfiles.remove(profile)
            platform.unregisterProfile(profile)
        }
    }

    private class ActiveDocument(val observation: DocumentObservation, initial: List<ExtensionInstallation>) {
        val eligible = initial.toMutableSet()
        var latestPhase = -1
        val endpoints = mutableMapOf<ExtensionInstallation, RuntimeEndpoint>()
    }

    private data class RequestToken(val request: MessageService.Request, val installation: InstallationRef)
    private data class PortToken(val port: MessageService.Port, val installation: InstallationRef)

    private data class Authority(val context: RuntimeContext, val lease: LeaseHandle)

    private data class QueuedEvent(val event: ApiEvent, val weight: Int, val storageArea: StorageArea?)

    private class WorkerApiCaller(
        override val scope: ExecutionScope,
        override val storagePartition: StoragePartition,
        override val manifestJson: JsonObject,
    ) : ExtensionApiCaller {
        override val trustedContext: Boolean = true
        override fun hasExtensionResource(path: String): Boolean = false
        override fun readExtensionResource(path: String, maxBytes: Long): ByteArray? = null
    }

    private inner class ActiveEndpoint(
        val endpoint: RuntimeEndpoint,
        val binding: LeaseBinding,
        override val scope: ExecutionScope,
        val extension: Revision,
        override val storagePartition: StoragePartition,
        override val trustedContext: Boolean,
    ) : ExtensionApiCaller {
        var authority: Authority? = null
        private val pendingEvents = ArrayDeque<QueuedEvent>()
        private var pendingChars = 0
        override val manifestJson: JsonObject get() = extension.manifestJson
        val storageAllowed: Boolean get() = permissions.allowsApi(scope, extension.permissions, "storage")

        private fun currentSnapshot(): InstalledExtension? = try {
            registry.get(extensionId).takeIf { it.enabled && it.identity == extension.identity && it.generation == extension.generation }
        } catch (_: IOException) {
            null
        }

        override fun hasExtensionResource(path: String): Boolean = currentSnapshot()?.resourceSize(path) != null
        override fun readExtensionResource(path: String, maxBytes: Long): ByteArray? = currentSnapshot()?.readResource(path, maxBytes)

        fun enqueue(event: ApiEvent, weight: Int, area: StorageArea? = null) {
            if (pendingEvents.size >= MAX_PENDING_EVENTS || weight > MAX_PENDING_EVENT_CHARS - pendingChars) return
            pendingEvents.addLast(QueuedEvent(event, weight, area))
            pendingChars += weight
        }

        fun drainEvents(): List<ApiEvent> = buildList {
            while (pendingEvents.isNotEmpty()) {
                val (event, weight, area) = pendingEvents.removeFirst()
                pendingChars -= weight
                if (area == null || (storageAllowed && apis.storage.allows(area, storagePartition, trustedContext))) add(event)
            }
        }
    }

    private companion object {
        const val MAX_DOCUMENTS = 1024
        const val MAX_PENDING_EVENTS = 32
        const val MAX_PENDING_EVENT_CHARS = 64 * 1024
        const val MAX_ALARM_TIMER_DELAY_MS = 60_000L
        const val MAX_PHASE_SCRIPT_BYTES = 256L * 1024
        const val MAX_URL_CHARS = 8192
        const val EVENT_ON_MESSAGE = "runtime.onMessage"
        const val EVENT_MESSAGE_RESPONSE = "runtime.onMessageResponse"
        const val EVENT_ON_CONNECT = "runtime.onConnect"
        const val EVENT_PORT_MESSAGE = "runtime.onPortMessage"
        const val EVENT_PORT_DISCONNECT = "runtime.onPortDisconnect"
        val WORKER_API_METHODS = setOf(
            "runtime.getPlatformInfo", "runtime.getManifest", "runtime.getVersion",
            "storage.local.get", "storage.local.getKeys", "storage.local.getBytesInUse",
            "storage.local.set", "storage.local.remove", "storage.local.clear",
            "storage.session.get", "storage.session.getKeys", "storage.session.getBytesInUse",
            "storage.session.set", "storage.session.remove", "storage.session.clear",
            "storage.session.setAccessLevel",
        )
        fun failure(code: String) = ApiReply(buildJsonObject { put("error", code) })
        fun success(value: JsonElement = JsonNull) = ApiReply(buildJsonObject { put("value", value) })
        fun LeaseHandle.ingress(world: World) = HostIngress(
            leaseId, world, binding.session, binding.frame, binding.document, binding.profile, binding.installation,
        )
    }
}
