package dev.cem.host.execution

import dev.cem.bridge.cdp.CdpClient
import dev.cem.bridge.cdp.CdpEvent
import dev.cem.bridge.cdp.CdpException
import dev.cem.bridge.cdp.CdpSession
import dev.cem.bridge.cdp.CdpTransport
import dev.cem.contract.DocumentKey
import dev.cem.contract.FrameKey
import dev.cem.contract.ProfileKey
import java.net.URI
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * CDP-first execution lifecycle for disposable targets that this backend created itself.
 *
 * The backend never enumerates, adopts, activates or attaches to a browser tab by target ID,
 * URL or title. A target authority can only be obtained from [createTarget]; the browser context,
 * target and session identifiers stay private. Every document authority is created from a
 * committed main-frame event on the target's own authenticated CDP session, and every isolated
 * world authority comes from a browser-attested `Runtime.executionContextCreated` event for that
 * frame and a backend-generated world name.
 *
 * There is deliberately no generic `send(method, params)` surface. The only CDP commands this
 * class can emit are the fixed, typed operations below. Navigation accepts http/https only; a URL
 * is a navigation destination, never an authorization or identity input. The created browser
 * contexts are off-the-record profile partitions, so callers cannot mistake them for the user's
 * normal profile.
 *
 * [CdpExecutionGrant] records the only supported integration scenario (host-created disposable
 * target). The backend is not wired into ChromeModule or the production Runtime, and it does not
 * change the production capability registry.
 */
internal class CdpExecutionBackend private constructor(
    private val client: CdpClient,
    private val grant: CdpExecutionGrant,
    private val config: Config,
) : AutoCloseable {
    data class Config(
        val maxTargets: Int = 4,
        val maxWorldsPerTarget: Int = 8,
        val maxScriptsPerWorld: Int = 32,
        val maxScriptChars: Int = 256 * 1024,
        val maxBindingPayloadChars: Int = 256 * 1024,
        val maxBindingEventsPerWindow: Int = 256,
        val bindingEventWindowMillis: Long = 1_000L,
        val commandTimeoutMillis: Long = 5_000L,
    ) {
        init {
            require(maxTargets > 0) { "maxTargets must be positive" }
            require(maxWorldsPerTarget > 0) { "maxWorldsPerTarget must be positive" }
            require(maxScriptsPerWorld > 0) { "maxScriptsPerWorld must be positive" }
            require(maxScriptChars > 0) { "maxScriptChars must be positive" }
            require(maxBindingPayloadChars > 0) { "maxBindingPayloadChars must be positive" }
            require(maxBindingEventsPerWindow > 0) { "maxBindingEventsPerWindow must be positive" }
            require(bindingEventWindowMillis > 0L) { "bindingEventWindowMillis must be positive" }
            require(commandTimeoutMillis > 0L) { "commandTimeoutMillis must be positive" }
        }
    }

    fun interface Listener {
        /**
         * Called serially on the CDP dispatcher with lifecycle changes. Implementations must not
         * block or call a suspend backend method from this callback; the CDP client cannot process
         * a response while its event dispatcher is suspended.
         */
        fun onEvent(event: CdpExecutionEvent)
    }

    private class TargetState(
        val authority: CdpTargetAuthority,
        val browserContextId: String,
        val targetId: String,
        val session: CdpSession,
    ) {
        val handle: Long get() = authority.handle
        var closed = false
        var initializing = true
        var pendingRegistrations = 0
        var mainFrameId: String? = null
        var frame: FrameKey? = null
        var document: DocumentState? = null
        val pending = ArrayDeque<CdpEvent>()
        val registrations = LinkedHashMap<Long, WorldRegistrationState>()
        val instances = LinkedHashMap<Long, WorldInstanceState>()
    }

    private class DocumentState(
        val authority: CdpDocumentAuthority,
        val loaderId: String,
        val frameId: String,
    ) {
        var closed = false
    }

    private class WorldRegistrationState(
        val authority: CdpWorldRegistration,
        val worldName: String,
        val bindingName: String,
        val receiverName: String,
    ) {
        val handle: Long get() = authority.handle
        var closed = false
        var pendingScripts = 0
        val scripts = LinkedHashMap<Long, String>()
    }

    private class WorldInstanceState(
        val authority: CdpWorldAuthority,
        val registration: WorldRegistrationState,
        val document: DocumentState,
        val contextId: Int,
        val uniqueContextId: String,
    ) {
        val handle: Long get() = authority.handle
        var closed = false
        var windowStartMillis = Long.MIN_VALUE
        var windowCount = 0
    }

    private class Removal(
        val target: TargetState,
        val registration: WorldRegistrationState,
        val events: List<CdpExecutionEvent>,
    )

    private val ownership = Any()
    private val lock = Any()
    private val listeners = ArrayList<Listener>()
    private val targets = LinkedHashMap<Long, TargetState>()
    private val targetsBySession = HashMap<String, TargetState>()
    private val targetsByTargetId = HashMap<String, TargetState>()
    private val pendingDisposals = LinkedHashSet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val random = SecureRandom()
    private var nextHandle = 1L
    private var pendingTargetCreations = 0
    private var closed = false

    init {
        client.addEventListener(::onEvent)
        client.addCloseListener(::onConnectionClosed)
    }

    suspend fun createTarget(): CdpTargetAuthority {
        synchronized(lock) {
            checkOpenLocked()
            if (targets.size + pendingTargetCreations >= config.maxTargets) {
                throw CdpExecutionFailure(CdpExecutionCode.TARGET_LIMIT)
            }
            pendingTargetCreations++
        }
        var browserContextId: String? = null
        var registered: TargetState? = null
        try {
            val context = send("Target.createBrowserContext", buildJsonObject { put("disposeOnDetach", true) })
            val contextId = context.stringField("browserContextId", 1, MAX_CDP_ID_CHARS)
                ?: throw CdpExecutionFailure(CdpExecutionCode.COMMAND_FAILED)
            browserContextId = contextId
            val created = send("Target.createTarget", buildJsonObject {
                put("url", "about:blank")
                put("browserContextId", contextId)
                put("background", true)
            })
            val targetId = created.stringField("targetId", 1, MAX_CDP_ID_CHARS)
                ?: throw CdpExecutionFailure(CdpExecutionCode.COMMAND_FAILED)
            val attached = send("Target.attachToTarget", buildJsonObject {
                put("targetId", targetId)
                put("flatten", true)
            })
            val sessionId = attached.stringField("sessionId", 1, MAX_CDP_ID_CHARS)
                ?: throw CdpExecutionFailure(CdpExecutionCode.COMMAND_FAILED)
            val state = synchronized(lock) {
                checkOpenLocked()
                val handle = nextHandleLocked()
                val authority = CdpTargetAuthority(
                    ownership,
                    handle,
                    ProfileKey(UUID.randomUUID().toString(), incognito = true),
                )
                TargetState(authority, contextId, targetId, client.session(sessionId)).also {
                    targets[handle] = it
                    targetsBySession[sessionId] = it
                    targetsByTargetId[targetId] = it
                }
            }
            registered = state
            send("Page.enable", JsonObject(emptyMap()), sessionId)
            send("Runtime.enable", JsonObject(emptyMap()), sessionId)
            val tree = send("Page.getFrameTree", JsonObject(emptyMap()), sessionId)
            val events = synchronized(lock) {
                if (state.closed) throw CdpExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN)
                val collected = mutableListOf<CdpExecutionEvent>(CdpExecutionEvent.TargetOpened(state.authority))
                collected += adoptFrameLocked(state, (tree["frameTree"] as? JsonObject)?.get("frame") as? JsonObject)
                state.initializing = false
                collected += drainPendingLocked(state)
                collected
            }
            publish(events)
            if (state.closed) throw CdpExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN)
            return state.authority
        } catch (cancelled: CancellationException) {
            cleanupFailedTarget(registered, browserContextId)
            throw cancelled
        } catch (failure: Throwable) {
            cleanupFailedTarget(registered, browserContextId)
            throw failure.normalized()
        } finally {
            synchronized(lock) { pendingTargetCreations-- }
        }
    }

    private suspend fun cleanupFailedTarget(state: TargetState?, contextId: String?) {
        if (state != null) {
            val events = synchronized(lock) {
                if (state.closed) {
                    emptyList()
                } else {
                    val retired = retireTargetLocked(state, CdpCloseReason.TARGET_CLOSED)
                    pendingDisposals.remove(state.browserContextId)
                    retired
                }
            }
            publish(events)
        }
        if (contextId != null) {
            withContext(NonCancellable) { disposeContextQuietly(contextId) }
        }
    }

    /**
     * Registers one target-scoped isolated world. The world name, binding name and receiver name
     * are generated by this backend. [Runtime.addBinding] is scoped to the named world so the main
     * world never receives the binding.
     */
    suspend fun registerWorld(target: CdpTargetAuthority): CdpWorldRegistration {
        requireOwnership(target)
        val state = synchronized(lock) {
            checkOpenLocked()
            val found = targets[target.handle]?.takeIf { it.authority === target && !it.closed }
                ?: throw CdpExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN)
            if (found.registrations.size + found.pendingRegistrations >= config.maxWorldsPerTarget) {
                throw CdpExecutionFailure(CdpExecutionCode.WORLD_LIMIT)
            }
            found.pendingRegistrations++
            found
        }
        val suffix = randomHex(8)
        val worldName = "cem_world_$suffix"
        val bindingName = "__cemBinding_$suffix"
        val receiverName = "__cemReceiver_$suffix"
        try {
            send("Runtime.addBinding", buildJsonObject {
                put("name", bindingName)
                put("executionContextName", worldName)
            }, state.session.id)
            return synchronized(lock) {
                checkOpenLocked()
                if (state.closed) throw CdpExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN)
                val handle = nextHandleLocked()
                val authority = CdpWorldRegistration(
                    ownership,
                    handle,
                    state.authority,
                    worldName,
                    bindingName,
                    receiverName,
                )
                state.registrations[handle] =
                    WorldRegistrationState(authority, worldName, bindingName, receiverName)
                authority
            }
        } finally {
            synchronized(lock) { state.pendingRegistrations-- }
        }
    }

    /**
     * Adds one document-start script to a registered world. This only affects documents committed
     * after the command; there is no backfill into the current document.
     */
    suspend fun addDocumentStartScript(
        registration: CdpWorldRegistration,
        source: String,
    ): CdpScriptHandle {
        requireOwnership(registration)
        if (source.isEmpty() || source.length > config.maxScriptChars) {
            throw CdpExecutionFailure(CdpExecutionCode.SCRIPT_LIMIT)
        }
        val pair = synchronized(lock) {
            checkOpenLocked()
            val state = targets[registration.target.handle]?.takeIf {
                it.authority === registration.target && !it.closed
            } ?: throw CdpExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN)
            val found = state.registrations[registration.handle]?.takeIf {
                it.authority === registration && !it.closed
            } ?: throw CdpExecutionFailure(CdpExecutionCode.WORLD_UNAVAILABLE)
            if (found.scripts.size + found.pendingScripts >= config.maxScriptsPerWorld) {
                throw CdpExecutionFailure(CdpExecutionCode.SCRIPT_LIMIT)
            }
            found.pendingScripts++
            state to found
        }
        val state = pair.first
        val registrationState = pair.second
        try {
            val response = send("Page.addScriptToEvaluateOnNewDocument", buildJsonObject {
                put("source", source)
                put("worldName", registrationState.worldName)
            }, state.session.id)
            val identifier = response.stringField("identifier", 1, MAX_CDP_ID_CHARS)
                ?: throw CdpExecutionFailure(CdpExecutionCode.COMMAND_FAILED)
            val handle = synchronized(lock) {
                if (state.closed || registrationState.closed ||
                    state.registrations[registrationState.handle] !== registrationState
                ) {
                    null
                } else {
                    val next = nextHandleLocked()
                    registrationState.scripts[next] = identifier
                    next
                }
            }
            if (handle == null) {
                withContext(NonCancellable) {
                    sendQuietly(
                        "Page.removeScriptToEvaluateOnNewDocument",
                        buildJsonObject { put("identifier", identifier) },
                        state.session.id,
                    )
                }
                throw CdpExecutionFailure(CdpExecutionCode.WORLD_UNAVAILABLE)
            }
            return CdpScriptHandle(ownership, handle, registration)
        } finally {
            synchronized(lock) { registrationState.pendingScripts-- }
        }
    }

    suspend fun removeScript(script: CdpScriptHandle): Boolean {
        requireOwnership(script)
        val pair = synchronized(lock) {
            val state = targets[script.registration.target.handle] ?: return false
            val registration = state.registrations[script.registration.handle]
                ?.takeIf { it.authority === script.registration } ?: return false
            val identifier = registration.scripts.remove(script.handle) ?: return false
            Triple(state, registration, identifier)
        }
        withContext(NonCancellable) {
            sendQuietly(
                "Page.removeScriptToEvaluateOnNewDocument",
                buildJsonObject { put("identifier", pair.third) },
                pair.first.session.id,
            )
        }
        return true
    }

    /**
     * Removes a world registration, closes its live contexts and best-effort removes its scripts
     * and binding. The target and its other worlds are unaffected.
     */
    suspend fun removeWorld(registration: CdpWorldRegistration): Boolean {
        requireOwnership(registration)
        val removal = synchronized(lock) {
            val state = targets[registration.target.handle] ?: return false
            val found = state.registrations.remove(registration.handle)
                ?.takeIf { it.authority === registration } ?: return false
            found.closed = true
            val events = mutableListOf<CdpExecutionEvent>()
            for (instance in state.instances.values.toList()) {
                if (instance.registration === found) {
                    events += closeInstanceLocked(state, instance, CdpCloseReason.WORLD_REMOVED)
                }
            }
            Removal(state, found, events)
        }
        publish(removal.events)
        withContext(NonCancellable) {
            for (identifier in removal.registration.scripts.values) {
                sendQuietly(
                    "Page.removeScriptToEvaluateOnNewDocument",
                    buildJsonObject { put("identifier", identifier) },
                    removal.target.session.id,
                )
            }
            sendQuietly(
                "Runtime.removeBinding",
                buildJsonObject { put("name", removal.registration.bindingName) },
                removal.target.session.id,
            )
        }
        return true
    }

    suspend fun reload(target: CdpTargetAuthority) {
        requireOwnership(target)
        val state = synchronized(lock) {
            checkOpenLocked()
            targets[target.handle]?.takeIf { it.authority === target && !it.closed }
                ?: throw CdpExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN)
        }
        val response = send("Page.reload", JsonObject(emptyMap()), state.session.id)
        if (response.stringField("errorText", 1, MAX_MESSAGE_CHARS) != null) {
            throw CdpExecutionFailure(CdpExecutionCode.NAVIGATION_FAILED)
        }
    }

    /** Navigates an owned target. The URL is a destination only; it never establishes identity. */
    suspend fun navigate(target: CdpTargetAuthority, url: String) {
        requireOwnership(target)
        val state = synchronized(lock) {
            checkOpenLocked()
            targets[target.handle]?.takeIf { it.authority === target && !it.closed }
                ?: throw CdpExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN)
        }
        val destination = supportedUrl(url)
        val response = send(
            "Page.navigate",
            buildJsonObject { put("url", destination) },
            state.session.id,
        )
        if (response.stringField("errorText", 1, MAX_MESSAGE_CHARS) != null) {
            throw CdpExecutionFailure(CdpExecutionCode.NAVIGATION_FAILED)
        }
    }

    /**
     * Delivers one JSON reply to the world's generated receiver function. The payload is parsed
     * and re-serialized before interpolation so a caller cannot turn it into a JavaScript
     * expression. Evaluation is addressed by the browser-attested unique context ID, never by a
     * numeric context ID or the main world.
     */
    suspend fun deliver(world: CdpWorldAuthority, payload: String): Boolean {
        requireOwnership(world)
        val pair = synchronized(lock) {
            checkOpenLocked()
            val state = targets[world.document.target.handle]?.takeIf {
                it.authority === world.document.target && !it.closed
            } ?: throw CdpExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN)
            val instance = state.instances[world.handle]?.takeIf {
                it.authority === world && !it.closed && !it.document.closed
            } ?: throw CdpExecutionFailure(CdpExecutionCode.WORLD_UNAVAILABLE)
            state to instance
        }
        if (payload.length > config.maxBindingPayloadChars) {
            throw CdpExecutionFailure(CdpExecutionCode.PAYLOAD_INVALID)
        }
        val element = try {
            Json.parseToJsonElement(payload)
        } catch (_: IllegalArgumentException) {
            throw CdpExecutionFailure(CdpExecutionCode.PAYLOAD_INVALID)
        }
        val wire = element.toString()
        if (wire.length > config.maxBindingPayloadChars) {
            throw CdpExecutionFailure(CdpExecutionCode.PAYLOAD_INVALID)
        }
        val receiver = pair.second.registration.receiverName
        if (!JS_IDENTIFIER.matches(receiver)) {
            throw CdpExecutionFailure(CdpExecutionCode.PAYLOAD_INVALID)
        }
        val response = send("Runtime.evaluate", buildJsonObject {
            put("uniqueContextId", pair.second.uniqueContextId)
            put("expression", "globalThis[${JsonPrimitive(receiver)}]($wire)")
            put("returnByValue", true)
        }, pair.first.session.id)
        return !response.containsKey("exceptionDetails")
    }

    /** Closes one owned target and disposes its browser context. */
    suspend fun closeTarget(target: CdpTargetAuthority): Boolean {
        requireOwnership(target)
        val retired = synchronized(lock) {
            val state = targets[target.handle]?.takeIf { it.authority === target } ?: return false
            val events = retireTargetLocked(state, CdpCloseReason.TARGET_CLOSED)
            pendingDisposals.remove(state.browserContextId)
            state.browserContextId to events
        }
        publish(retired.second)
        disposeContextQuietly(retired.first)
        return true
    }

    /**
     * Gracefully closes every target, disposing its browser context before closing the connection.
     * Idempotent; [close] is the non-suspending fallback that relies on `disposeOnDetach`.
     */
    suspend fun shutdown() {
        val snapshot = synchronized(lock) {
            if (closed) {
                return
            }
            closed = true
            pendingDisposals.clear()
            val contexts = targets.values.map { it.browserContextId }
            val events = targets.values.toList().flatMap {
                retireTargetLocked(it, CdpCloseReason.BACKEND_CLOSED)
            }
            contexts to events
        }
        publish(snapshot.second)
        withContext(NonCancellable) {
            for (context in snapshot.first.distinct()) {
                disposeContextQuietly(context)
            }
        }
        scope.cancel()
        client.close()
    }

    override fun close() {
        val events = synchronized(lock) {
            if (closed) {
                return
            }
            closed = true
            pendingDisposals.clear()
            targets.values.toList().flatMap {
                retireTargetLocked(it, CdpCloseReason.BACKEND_CLOSED)
            }
        }
        scope.cancel()
        publish(events)
        client.close()
    }

    /** Adds a lifecycle listener after connection. The listener shares the backend's lifetime. */
    fun addListener(listener: Listener): AutoCloseable {
        synchronized(lock) {
            checkOpenLocked()
            listeners += listener
        }
        return AutoCloseable { synchronized(lock) { listeners.remove(listener) } }
    }

    private fun onEvent(event: CdpEvent) {
        val events = synchronized(lock) {
            if (closed) return
            val sessionId = event.sessionId
            if (sessionId == null) onBrowserEventLocked(event) else onSessionEventLocked(sessionId, event)
        }
        publish(events)
        drainDisposalsAsync()
    }

    private fun onConnectionClosed(@Suppress("UNUSED_PARAMETER") failure: CdpException) {
        val events = synchronized(lock) {
            if (closed) return
            closed = true
            pendingDisposals.clear()
            targets.values.toList().flatMap {
                retireTargetLocked(it, CdpCloseReason.CONNECTION_LOST)
            }
        }
        scope.cancel()
        publish(events)
    }

    private fun onBrowserEventLocked(event: CdpEvent): List<CdpExecutionEvent> = when (event.method) {
        "Target.detachedFromTarget" -> {
            val sessionId = event.params.stringField("sessionId", 1, MAX_CDP_ID_CHARS)
            val state = sessionId?.let(targetsBySession::get)
            if (state == null) emptyList() else retireTargetLocked(state, CdpCloseReason.SESSION_DETACHED)
        }
        "Target.targetDestroyed" -> {
            val targetId = event.params.stringField("targetId", 1, MAX_CDP_ID_CHARS)
            val state = targetId?.let(targetsByTargetId::get)
            if (state == null) emptyList() else retireTargetLocked(state, CdpCloseReason.TARGET_CLOSED)
        }
        "Target.targetCrashed" -> {
            val targetId = event.params.stringField("targetId", 1, MAX_CDP_ID_CHARS)
            val state = targetId?.let(targetsByTargetId::get)
            if (state == null) emptyList() else retireTargetLocked(state, CdpCloseReason.RENDERER_CRASHED)
        }
        else -> emptyList()
    }

    private fun onSessionEventLocked(
        sessionId: String,
        event: CdpEvent,
    ): List<CdpExecutionEvent> {
        val state = targetsBySession[sessionId] ?: return emptyList()
        if (state.closed) return emptyList()
        if (state.initializing) {
            if (state.pending.size >= MAX_PENDING_EVENTS) {
                return retireTargetLocked(state, CdpCloseReason.PROTOCOL_VIOLATION)
            }
            state.pending.addLast(event)
            return emptyList()
        }
        return dispatchSessionEventLocked(state, event)
    }

    private fun drainPendingLocked(state: TargetState): List<CdpExecutionEvent> {
        val events = mutableListOf<CdpExecutionEvent>()
        while (state.pending.isNotEmpty() && !state.closed) {
            events += dispatchSessionEventLocked(state, state.pending.removeFirst())
        }
        state.pending.clear()
        return events
    }

    private fun dispatchSessionEventLocked(
        state: TargetState,
        event: CdpEvent,
    ): List<CdpExecutionEvent> {
        if (state.closed) return emptyList()
        return when (event.method) {
        "Page.frameNavigated" -> adoptFrameLocked(state, event.params?.get("frame") as? JsonObject)
        "Page.frameDetached" -> {
            val frameId = event.params.stringField("frameId", 1, MAX_CDP_ID_CHARS) ?: return emptyList()
            if (frameId != state.mainFrameId) return emptyList()
            val events = state.document?.let {
                closeDocumentLocked(state, it, CdpCloseReason.FRAME_DETACHED)
            }.orEmpty()
            state.mainFrameId = null
            state.frame = null
            events
        }
        "Runtime.executionContextCreated" -> openWorldLocked(state, event.params)
        "Runtime.executionContextDestroyed" -> closeDestroyedContextLocked(state, event.params)
        "Runtime.executionContextsCleared" -> closeAllInstancesLocked(state, CdpCloseReason.CONTEXT_CLEARED)
        "Runtime.bindingCalled" -> bindingCalledLocked(state, event.params)
        "Inspector.targetCrashed" -> retireTargetLocked(state, CdpCloseReason.RENDERER_CRASHED)
        "Inspector.detached" -> retireTargetLocked(state, CdpCloseReason.SESSION_DETACHED)
        else -> emptyList()
        }
    }

    private fun adoptFrameLocked(state: TargetState, frame: JsonObject?): List<CdpExecutionEvent> {
        if (frame == null) return emptyList()
        val frameId = frame.stringField("id", 1, MAX_CDP_ID_CHARS) ?: return emptyList()
        if (!frame.stringField("parentId", 0, MAX_CDP_ID_CHARS).isNullOrEmpty()) return emptyList()
        val loaderId = frame.stringField("loaderId", 1, MAX_LOADER_ID_CHARS) ?: return emptyList()
        val url = frame.stringField("url", 0, MAX_URL_CHARS) ?: ""
        return commitFrameLocked(state, frameId, loaderId, url)
    }

    private fun commitFrameLocked(
        state: TargetState,
        frameId: String,
        loaderId: String,
        url: String,
    ): List<CdpExecutionEvent> {
        val events = mutableListOf<CdpExecutionEvent>()
        if (state.mainFrameId != frameId) {
            state.document?.let { events += closeDocumentLocked(state, it, CdpCloseReason.NAVIGATION) }
            state.mainFrameId = frameId
            state.frame = FrameKey(UUID.randomUUID().toString())
        } else {
            val current = state.document
            if (current != null) {
                if (current.loaderId == loaderId) return emptyList()
                events += closeDocumentLocked(state, current, CdpCloseReason.NAVIGATION)
            }
        }
        val frame = state.frame ?: return events
        val handle = nextHandleLocked()
        val authority = CdpDocumentAuthority(
            ownership,
            handle,
            state.authority,
            frame,
            DocumentKey(UUID.randomUUID().toString()),
            url,
        )
        state.document = DocumentState(authority, loaderId, frameId)
        events += CdpExecutionEvent.DocumentOpened(authority)
        return events
    }

    private fun closeDocumentLocked(
        state: TargetState,
        document: DocumentState,
        reason: CdpCloseReason,
    ): List<CdpExecutionEvent> {
        if (document.closed) return emptyList()
        document.closed = true
        if (state.document === document) state.document = null
        val events = mutableListOf<CdpExecutionEvent>()
        for (instance in state.instances.values.toList()) {
            if (instance.document === document) {
                events += closeInstanceLocked(state, instance, reason)
            }
        }
        events += CdpExecutionEvent.DocumentClosed(document.authority, reason)
        return events
    }

    private fun openWorldLocked(
        state: TargetState,
        params: JsonObject?,
    ): List<CdpExecutionEvent> {
        val context = params?.get("context") as? JsonObject ?: return emptyList()
        val id = context.positiveInt("id") ?: return emptyList()
        val uniqueId = context.stringField("uniqueId", 1, MAX_UNIQUE_CONTEXT_CHARS) ?: return emptyList()
        val name = context.stringField("name", 1, MAX_WORLD_NAME_CHARS) ?: return emptyList()
        val aux = context["auxData"] as? JsonObject ?: return emptyList()
        val frameId = aux.stringField("frameId", 1, MAX_CDP_ID_CHARS) ?: return emptyList()
        val isDefault = aux.booleanField("isDefault") ?: return emptyList()
        val type = aux.stringField("type", 1, 32) ?: return emptyList()
        if (isDefault || type != "isolated" || frameId != state.mainFrameId) return emptyList()
        val document = state.document?.takeIf { !it.closed } ?: return emptyList()
        val registration = state.registrations.values.singleOrNull {
            !it.closed && it.worldName == name
        } ?: return emptyList()
        val events = mutableListOf<CdpExecutionEvent>()
        state.instances.values.firstOrNull {
            it.registration === registration && it.document === document && !it.closed
        }?.let { events += closeInstanceLocked(state, it, CdpCloseReason.CONTEXT_REPLACED) }
        val handle = nextHandleLocked()
        val authority = CdpWorldAuthority(
            ownership,
            handle,
            registration.authority,
            document.authority,
            id,
            uniqueId,
        )
        state.instances[handle] = WorldInstanceState(
            authority,
            registration,
            document,
            id,
            uniqueId,
        )
        events += CdpExecutionEvent.WorldOpened(authority)
        return events
    }

    private fun closeDestroyedContextLocked(
        state: TargetState,
        params: JsonObject?,
    ): List<CdpExecutionEvent> {
        val id = params.positiveInt("executionContextId")
        val uniqueId = params.stringField("executionContextUniqueId", 1, MAX_UNIQUE_CONTEXT_CHARS)
        if (id == null && uniqueId == null) return emptyList()
        val matches = state.instances.values.filter { instance ->
            !instance.closed &&
                ((id != null && instance.contextId == id) ||
                    (uniqueId != null && instance.uniqueContextId == uniqueId))
        }
        if (matches.isEmpty()) return emptyList()
        val events = mutableListOf<CdpExecutionEvent>()
        for (instance in matches) {
            events += closeInstanceLocked(state, instance, CdpCloseReason.CONTEXT_DESTROYED)
        }
        return events
    }

    private fun closeAllInstancesLocked(
        state: TargetState,
        reason: CdpCloseReason,
    ): List<CdpExecutionEvent> {
        val events = mutableListOf<CdpExecutionEvent>()
        for (instance in state.instances.values.toList()) {
            events += closeInstanceLocked(state, instance, reason)
        }
        return events
    }

    private fun bindingCalledLocked(
        state: TargetState,
        params: JsonObject?,
    ): List<CdpExecutionEvent> {
        val contextId = params.positiveInt("executionContextId") ?: return emptyList()
        val name = params.stringField("name", 1, MAX_WORLD_NAME_CHARS) ?: return emptyList()
        val payload = params.stringField("payload", 0, config.maxBindingPayloadChars)
            ?: return emptyList()
        val instance = state.instances.values.firstOrNull {
            !it.closed && it.contextId == contextId && it.registration.bindingName == name
        } ?: return emptyList()
        val now = System.nanoTime() / 1_000_000L
        if (instance.windowStartMillis == Long.MIN_VALUE || now < instance.windowStartMillis ||
            now - instance.windowStartMillis >= config.bindingEventWindowMillis
        ) {
            instance.windowStartMillis = now
            instance.windowCount = 0
        }
        if (instance.windowCount >= config.maxBindingEventsPerWindow) {
            return closeInstanceLocked(state, instance, CdpCloseReason.MESSAGE_LIMIT)
        }
        instance.windowCount++
        return listOf(CdpExecutionEvent.BindingMessage(instance.authority, payload))
    }

    private fun closeInstanceLocked(
        state: TargetState,
        instance: WorldInstanceState,
        reason: CdpCloseReason,
    ): List<CdpExecutionEvent> {
        if (instance.closed) return emptyList()
        instance.closed = true
        state.instances.remove(instance.handle)
        return listOf(CdpExecutionEvent.WorldClosed(instance.authority, reason))
    }

    private fun retireTargetLocked(
        state: TargetState,
        reason: CdpCloseReason,
    ): List<CdpExecutionEvent> {
        if (state.closed) return emptyList()
        state.closed = true
        targets.remove(state.handle)
        targetsBySession.remove(state.session.id)
        targetsByTargetId.remove(state.targetId)
        val events = mutableListOf<CdpExecutionEvent>()
        state.document?.let { events += closeDocumentLocked(state, it, reason) }
        for (instance in state.instances.values.toList()) {
            events += closeInstanceLocked(state, instance, reason)
        }
        for (registration in state.registrations.values.toList()) {
            registration.closed = true
            state.registrations.remove(registration.handle)
        }
        events += CdpExecutionEvent.TargetClosed(state.authority, reason)
        pendingDisposals += state.browserContextId
        return events
    }

    private fun drainDisposalsAsync() {
        val ids = synchronized(lock) {
            if (pendingDisposals.isEmpty()) return
            pendingDisposals.toList().also { pendingDisposals.clear() }
        }
        if (ids.isEmpty()) return
        scope.launch {
            for (id in ids) disposeContextQuietly(id)
        }
    }

    private suspend fun disposeContextQuietly(browserContextId: String) {
        sendQuietly(
            "Target.disposeBrowserContext",
            buildJsonObject { put("browserContextId", browserContextId) },
            null,
        )
    }

    private suspend fun send(
        method: String,
        params: JsonObject,
        sessionId: String? = null,
    ): JsonObject = try {
        client.send(method, params, sessionId, config.commandTimeoutMillis)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        throw failure.normalized()
    }

    private suspend fun sendQuietly(
        method: String,
        params: JsonObject,
        sessionId: String?,
    ): Boolean = try {
        client.send(method, params, sessionId, config.commandTimeoutMillis)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun publish(events: List<CdpExecutionEvent>) {
        if (events.isEmpty()) return
        val snapshot = synchronized(lock) { listeners.toList() }
        for (listener in snapshot) {
            for (event in events) {
                try {
                    listener.onEvent(event)
                } catch (_: Throwable) {
                    // A listener cannot change lifecycle state or stop later delivery.
                }
            }
        }
    }

    private fun supportedUrl(value: String): String {
        if (value.length !in 1..MAX_URL_CHARS || value.any { it.isISOControl() }) {
            throw CdpExecutionFailure(CdpExecutionCode.URL_UNSUPPORTED)
        }
        val uri = try {
            URI(value)
        } catch (_: Exception) {
            throw CdpExecutionFailure(CdpExecutionCode.URL_UNSUPPORTED)
        }
        if (uri.scheme?.lowercase() !in SUPPORTED_SCHEMES || uri.host.isNullOrBlank() ||
            uri.userInfo != null
        ) {
            throw CdpExecutionFailure(CdpExecutionCode.URL_UNSUPPORTED)
        }
        return value
    }

    private fun requireOwnership(target: CdpTargetAuthority) {
        if (target.ownership !== ownership) {
            throw CdpExecutionFailure(CdpExecutionCode.AUTHORITY_UNKNOWN)
        }
    }

    private fun requireOwnership(document: CdpDocumentAuthority) {
        if (document.ownership !== ownership) {
            throw CdpExecutionFailure(CdpExecutionCode.AUTHORITY_UNKNOWN)
        }
    }

    private fun requireOwnership(registration: CdpWorldRegistration) {
        if (registration.ownership !== ownership) {
            throw CdpExecutionFailure(CdpExecutionCode.AUTHORITY_UNKNOWN)
        }
    }

    private fun requireOwnership(world: CdpWorldAuthority) {
        if (world.ownership !== ownership) {
            throw CdpExecutionFailure(CdpExecutionCode.AUTHORITY_UNKNOWN)
        }
    }

    private fun requireOwnership(script: CdpScriptHandle) {
        if (script.ownership !== ownership) {
            throw CdpExecutionFailure(CdpExecutionCode.AUTHORITY_UNKNOWN)
        }
    }

    private fun checkOpenLocked() {
        if (closed) throw CdpExecutionFailure(CdpExecutionCode.EXECUTION_CLOSED)
    }

    private fun nextHandleLocked(): Long {
        if (nextHandle == Long.MAX_VALUE) {
            throw CdpExecutionFailure(CdpExecutionCode.EXECUTION_CLOSED)
        }
        return nextHandle++
    }

    private fun randomHex(bytes: Int): String {
        val values = ByteArray(bytes).also(random::nextBytes)
        val builder = StringBuilder(values.size * 2)
        for (value in values) {
            val unsigned = value.toInt() and 0xFF
            builder.append(HEX[(unsigned ushr 4) and 0x0F])
            builder.append(HEX[unsigned and 0x0F])
        }
        return builder.toString()
    }

    companion object {
        suspend fun connect(
            transport: CdpTransport,
            grant: CdpExecutionGrant,
            config: Config = Config(),
        ): CdpExecutionBackend {
            val client = try {
                CdpClient(
                    transport,
                    CdpClient.Config(defaultTimeoutMillis = config.commandTimeoutMillis),
                )
            } catch (failure: Throwable) {
                runCatching { transport.close() }
                throw failure
            }
            try {
                val version = client.send(
                    "Browser.getVersion",
                    timeoutMillis = config.commandTimeoutMillis,
                )
                val product = version.stringField("product", 1, 128)
                if (product != grant.verifiedProduct) {
                    throw CdpExecutionFailure(CdpExecutionCode.BUILD_MISMATCH)
                }
                return CdpExecutionBackend(client, grant, config)
            } catch (cancelled: CancellationException) {
                client.close()
                throw cancelled
            } catch (failure: Throwable) {
                client.close()
                throw failure.normalized()
            }
        }

        private const val MAX_CDP_ID_CHARS = 1_024
        private const val MAX_LOADER_ID_CHARS = 512
        private const val MAX_UNIQUE_CONTEXT_CHARS = 512
        private const val MAX_WORLD_NAME_CHARS = 128
        private const val MAX_URL_CHARS = 8_192
        private const val MAX_MESSAGE_CHARS = 2_048
        private const val MAX_PENDING_EVENTS = 64
        private val SUPPORTED_SCHEMES = setOf("http", "https")
        private val JS_IDENTIFIER = Regex("[A-Za-z_$][A-Za-z0-9_$]{0,63}")
        private val HEX = "0123456789abcdef".toCharArray()
    }
}

private fun JsonObject?.stringField(
    key: String,
    minLength: Int,
    maxLength: Int,
): String? {
    val value = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return value.takeIf { it.length in minLength..maxLength }
}

private fun JsonObject?.positiveInt(key: String): Int? =
    ((this?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull)
        ?.takeIf { it > 0 }

private fun JsonObject?.booleanField(key: String): Boolean? =
    (this?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

private fun CdpException.executionCode(): CdpExecutionCode = when (this) {
    is CdpException.Closed, is CdpException.Disconnected -> CdpExecutionCode.EXECUTION_CLOSED
    is CdpException.Timeout -> CdpExecutionCode.COMMAND_TIMEOUT
    is CdpException.SessionClosed -> CdpExecutionCode.TARGET_UNKNOWN
    else -> CdpExecutionCode.COMMAND_FAILED
}

private fun Throwable.normalized(): CdpExecutionFailure = when (this) {
    is CdpExecutionFailure -> this
    is CdpException -> CdpExecutionFailure(executionCode(), this)
    else -> CdpExecutionFailure(CdpExecutionCode.COMMAND_FAILED, this)
}
