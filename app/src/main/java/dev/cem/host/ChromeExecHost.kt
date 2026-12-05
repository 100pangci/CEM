package dev.cem.host

import android.os.Handler
import android.os.Looper
import dev.cem.host.discovery.HostAnchorProfile
import dev.cem.manager.ChromeManagerClient
import dev.cem.manager.ExecutionBatch
import dev.cem.manager.ManagerFailure
import dev.cem.runtime.manifest.RunAt
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.resume

/**
 * Debug-only execution lab: runs installed CEM content scripts in ordinary Chrome tabs.
 *
 * Chrome itself still parses the page, owns site isolation and decides what the page may do.
 * This host only evaluates the extension's own files in Chrome's own isolated world through
 * `RenderFrameHost.executeJavaScriptInIsolatedWorld(String, JavaScriptCallback)` — the same
 * audited entry point the earlier Java lab used. It never touches cookies, network requests,
 * Chrome settings or the main world.
 *
 * Everything the page or the extension sends is untrusted. Documents are opened only for
 * non-incognito main frames with an `http(s)` committed URL; the manager re-validates URL,
 * profile, document and extension generation on every call and refuses anything else.
 *
 * All Chrome objects are only touched on the UI thread. Document bookkeeping that the pump
 * coroutine shares with hook callbacks is guarded by [lock].
 */
internal class ChromeExecHost private constructor(
    private val abi: Chrome158Bindings,
    private val module: XposedModule,
    private val client: ChromeManagerClient,
    private val report: (String, String) -> Unit,
) {
    private class TabEntry(tab: Any, val profile: String) {
        val ref = WeakReference(tab)
        var contents: ContentsEntry? = null
    }

    private class ContentsEntry(val tab: TabEntry, val frame: String) {
        var ref: WeakReference<Any>? = null
        var contents: Any? = null
        var proxy: Any? = null
        var doc: DocumentState? = null
    }

    private class DocumentState(val id: String, val url: String) {
        val endpoints = LinkedHashMap<String, EndpointState>()
        @Volatile var pump: Job? = null
        @Volatile var closed = false
    }

    private class EndpointState(val endpoint: String, val context: String, val channel: String) {
        @Volatile var bound = false
        @Volatile var installed = false
    }

    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    /** Outlives [stop]; only used to release the manager-side session after the host stops. */
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = UUID.randomUUID().toString()
    private val hooks = mutableListOf<HookHandle>()
    private val lock = Any()
    private val tabs = IdentityHashMap<Any, TabEntry>()
    private val profiles = IdentityHashMap<Any, String>()
    private val contentsEntries = IdentityHashMap<Any, ContentsEntry>()
    private val mainFrames = IdentityHashMap<Any, Any>()
    private val pending = ConcurrentHashMap<Any, (String?) -> Unit>()
    private val contentApi: String
    @Volatile private var running = false
    private var documents = 0
    private var consecutiveFailures = 0

    init {
        val stream = ChromeExecHost::class.java.getResourceAsStream("/dev/cem/runtime/content-api.js")
        contentApi = requireNotNull(stream) { "content-api.js missing" }
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        require(contentApi.isNotBlank() && contentApi.length <= ChromeExecScripts.MAX_SCRIPT_CHARS / 2)
    }

    private fun start() {
        check(Looper.myLooper() === ui.looper)
        guarded("setup_failed") {
            after(abi.tabShow) { tab, _ -> discover(tab) }
            after(abi.tabDestroy) { tab, _ -> tabs.remove(tab)?.let { closeContents(it.contents) } }
            after(abi.startNav) { proxy, _ -> scoped(proxy) { closeDocument(it) } }
            after(abi.primaryPage) { proxy, _ -> scoped(proxy) { closeDocument(it) } }
            after(abi.elementAvailable) { proxy, _ ->
                scoped(proxy) { if (it.doc != null) launchPhase(it, RunAt.DOCUMENT_START) else launchDocument(it) }
            }
            after(abi.domLoaded) { proxy, _ -> scoped(proxy) { launchPhase(it, RunAt.DOCUMENT_END) } }
            after(abi.finishLoad) { proxy, _ -> scoped(proxy) { launchPhase(it, RunAt.DOCUMENT_IDLE) } }
            after(abi.destroyContents) { proxy, _ -> byProxy(proxy)?.let(::closeContents) }
            after(abi.gone) { proxy, _ -> byProxy(proxy)?.let(::closeContents) }
            running = true
            report("exec_host", "result=armed")
        }
    }

    private fun after(method: Method, body: (Any, List<Any?>) -> Unit) {
        hooks += module.hook(method).setExceptionMode(ExceptionMode.PROTECTIVE).intercept { chain ->
            val result = chain.proceed()
            if (running && Looper.myLooper() === ui.looper) guarded("observation_failed") {
                chain.thisObject?.let { body(it, chain.args) }
            }
            result
        }
    }

    private fun discover(tab: Any) {
        if (abi.tabPrivate.invoke(tab) != false || abi.tabDestroyed.invoke(tab) != false) return
        val existing = tabs[tab]
        if (existing != null) {
            refreshContents(existing, tab)
            return
        }
        val profile = abi.tabProfile.invoke(tab) ?: return
        if (abi.profilePrivate.invoke(profile) != false) return
        val profileId = profiles.getOrPut(profile) { UUID.randomUUID().toString() }
        if (tabs.size >= MAX_TABS) return
        val entry = TabEntry(tab, profileId)
        tabs[tab] = entry
        refreshContents(entry, tab)
    }

    private fun refreshContents(entry: TabEntry, tab: Any): ContentsEntry? {
        val current = abi.tabContents.invoke(tab)?.takeIf {
            abi.contentsDestroyed.invoke(it) == false && abi.contentsPrivate.invoke(it) == false
        } ?: return null
        val existing = entry.contents
        if (existing != null && existing.contents === current) return existing
        closeContents(existing)
        val main = abi.mainFrame.invoke(current) ?: return null
        val contents = ContentsEntry(entry, UUID.randomUUID().toString())
        contents.ref = WeakReference(current)
        contents.contents = current
        abi.proxy.invoke(null, current)?.let { contents.proxy = it }
        contentsEntries[current] = contents
        mainFrames[current] = main
        entry.contents = contents
        return contents
    }

    private fun byProxy(proxy: Any): ContentsEntry? =
        contentsEntries.values.firstOrNull { it.proxy === proxy }

    private fun scoped(proxy: Any, block: (ContentsEntry) -> Unit) {
        val contents = byProxy(proxy) ?: return
        if (contents.ref?.get() == null) return
        block(contents)
    }

    private fun launchDocument(contents: ContentsEntry) {
        if (!running || contents.doc != null) return
        val webContents = contents.ref?.get() ?: return
        val main = mainFrames[webContents] ?: return
        if (abi.framePrivate.invoke(main) != false) return
        val url = abi.committedUrl(main) ?: return
        if (!isSupportedUrl(url)) return
        synchronized(lock) {
            if (contents.doc != null || documents >= MAX_DOCUMENTS) return
            documents++
            contents.doc = DocumentState(UUID.randomUUID().toString(), url)
        }
        val doc = synchronized(lock) { contents.doc } ?: return
        scope.launch {
            try {
                client.openRuntimeDocument(
                    session, contents.tab.profile, contents.frame, doc.id, url,
                    mainFrame = true, offTheRecord = false,
                )
                consecutiveFailures = 0
                report("exec_doc", "result=opened")
                phase(contents, doc, RunAt.DOCUMENT_START)
            } catch (failure: ManagerFailure) {
                abandon(contents, doc)
                onFailure("open", failure.code)
            } catch (_: Exception) {
                abandon(contents, doc)
                onFailure("open", "NONE")
            }
        }
    }

    private fun launchPhase(contents: ContentsEntry, requested: RunAt) {
        val doc = synchronized(lock) { contents.doc } ?: return
        scope.launch { phase(contents, doc, requested) }
    }

    private suspend fun phase(contents: ContentsEntry, doc: DocumentState, requested: RunAt) {
        if (doc.closed) return
        val frame = currentFrame(contents) ?: return
        if (committedUrl(frame) != doc.url) {
            closeDocumentAsync(contents)
            return
        }
        val result = try {
            client.runtimePhase(session, contents.tab.profile, contents.frame, doc.id, requested.wireName)
        } catch (failure: ManagerFailure) {
            onFailure("phase", failure.code)
            return
        } catch (_: Exception) {
            onFailure("phase", "NONE")
            return
        }
        var installedNow = 0
        for (batch in result.batches) {
            if (doc.closed || batch.scripts.isEmpty()) continue
            val state = endpoint(doc, batch.endpoint) ?: continue
            if (!bind(state)) continue
            if (!install(contents, doc, state, batch)) continue
            installedNow++
            startPump(contents, doc)
        }
        report(
            "exec_phase",
            "timing=${requested.wireName};batches=${result.batches.size};installed=$installedNow;" +
                "unavailable=${result.unavailable.size}",
        )
    }

    private fun endpoint(doc: DocumentState, token: String): EndpointState? {
        val context = UUID.randomUUID().toString()
        return synchronized(lock) {
            if (doc.closed) return null
            doc.endpoints.getOrPut(token) {
                EndpointState(token, context, ChromeExecScripts.channelFor(token))
            }
        }
    }

    private suspend fun bind(state: EndpointState): Boolean {
        if (state.bound) return true
        try {
            // The provider fails the call itself when the manager refuses the context.
            client.bindRuntimeEndpoint(state.endpoint, state.context)
        } catch (failure: ManagerFailure) {
            onFailure("bind", failure.code)
            return false
        } catch (_: Exception) {
            onFailure("bind", "NONE")
            return false
        }
        runCatching { client.listenRuntimeMessages(state.endpoint, state.context, true) }
        state.bound = true
        return true
    }

    /**
     * Installs the binding once per endpoint/document, then evaluates this timing's files one
     * at a time, exactly like Chrome. Re-installing would discard listeners registered by a
     * previous timing; a throwing file never stops the next one.
     */
    private suspend fun install(
        contents: ContentsEntry,
        doc: DocumentState,
        state: EndpointState,
        batch: ExecutionBatch,
    ): Boolean {
        val frame = currentFrame(contents) ?: return false
        if (!state.installed) {
            val metadata = ChromeExecScripts.metadata(
                batch.extensionId, batch.manifestText, batch.apiSurfaceJson, batch.storageAllowed,
            )
            val install = ChromeExecScripts.installScript(contentApi, metadata, state.channel)
            if (evaluate(frame, install, INSTALL_TIMEOUT_MILLIS) == null) return false
            state.installed = true
        }
        var executed = 0
        var skipped = 0
        for (script in batch.scripts) {
            if (doc.closed) return false
            if (committedUrl(frame) != doc.url) return false
            // Select this installation's binding, then run the file unaltered as a world script.
            // A file that throws is reported by Chrome as an exception and never blocks the next.
            val bound = ChromeExecScripts.stringResult(
                evaluate(frame, ChromeExecScripts.bindScript(state.channel), SCRIPT_TIMEOUT_MILLIS),
            )
            if (bound != "OK") {
                skipped++
                continue
            }
            if (evaluate(frame, script.text, SCRIPT_TIMEOUT_MILLIS) != null) executed++
        }
        report(
            "exec_install",
            "extension=${batch.extensionId};scripts=${batch.scripts.size};executed=$executed;skipped=$skipped",
        )
        return true
    }

    private fun startPump(contents: ContentsEntry, doc: DocumentState) {
        if (doc.pump != null) return
        doc.pump = scope.launch {
            while (isActive && running && !doc.closed) {
                val worked = pump(contents, doc)
                delay(if (worked) PUMP_ACTIVE_DELAY_MILLIS else PUMP_IDLE_DELAY_MILLIS)
            }
        }
    }

    private suspend fun pump(contents: ContentsEntry, doc: DocumentState): Boolean {
        val frame = currentFrame(contents) ?: return false
        if (doc.closed) return false
        if (committedUrl(frame) != doc.url) {
            closeDocumentAsync(contents)
            return false
        }
        var worked = false
        for (state in synchronized(lock) { doc.endpoints.values.toList() }) {
            if (doc.closed || !state.installed) break
            val requests = ChromeExecScripts.decodeRequests(
                evaluate(frame, ChromeExecScripts.drainScript(state.channel, MAX_REQUESTS_PER_PUMP), EVAL_TIMEOUT_MILLIS),
                MAX_REQUESTS_PER_PUMP,
            )
            val replies = ArrayList<Pair<Int, String>>(requests.size)
            val events = ArrayList<Pair<String, String>>()
            for ((seq, wire) in requests) {
                try {
                    val reply = client.dispatchRuntimeRequest(state.endpoint, state.context, wire)
                    replies += seq to reply.wire
                    reply.events.forEach { events += it.name to it.arguments }
                } catch (failure: ManagerFailure) {
                    replies += seq to failureReply(failure.code)
                } catch (_: Exception) {
                    replies += seq to """{"error":"INVALID_CONTEXT"}"""
                }
                worked = true
            }
            val drained = try {
                client.drainRuntimeEvents(state.endpoint, state.context)
            } catch (_: Exception) {
                emptyList()
            }
            drained.forEach { events += it.name to it.arguments }
            if (drained.isNotEmpty()) worked = true
            if (replies.isNotEmpty() || events.isNotEmpty()) {
                val payload = ChromeExecScripts.payload(replies, events.take(MAX_EVENTS_PER_PUMP))
                evaluate(frame, ChromeExecScripts.deliverScript(state.channel, payload), EVAL_TIMEOUT_MILLIS)
            }
        }
        return worked
    }

    private fun failureReply(code: String): String =
        if (CODE.matches(code)) """{"error":${JsonPrimitive(code)}}""" else """{"error":"INVALID_CONTEXT"}"""

    /** UI-thread only: both maps are populated and removed by hook callbacks. */
    private fun frameNow(contents: ContentsEntry): Any? {
        val webContents = contents.ref?.get() ?: return null
        return mainFrames[webContents]
    }

    private suspend fun currentFrame(contents: ContentsEntry): Any? = onUi { frameNow(contents) }

    /** Reflects a GURL accessor; only valid on the UI thread, so post there from coroutines. */
    private suspend fun committedUrl(frame: Any): String? = onUi { abi.committedUrl(frame) }

    private suspend fun <T> onUi(block: () -> T?): T? = suspendCancellableCoroutine { continuation ->
        val posted = ui.post {
            val value = try {
                block()
            } catch (_: Exception) {
                null
            } catch (_: LinkageError) {
                null
            }
            if (continuation.isActive) continuation.resume(value)
        }
        if (!posted && continuation.isActive) continuation.resume(null)
    }

    private suspend fun evaluate(frame: Any, script: String, timeoutMillis: Long): String? {
        if (script.length > ChromeExecScripts.MAX_SCRIPT_CHARS) return null
        val key = Any()
        return suspendCancellableCoroutine { continuation ->
            pending[key] = { value -> if (continuation.isActive) continuation.resume(value) }
            val owner = WeakReference(this)
            val frameRef = WeakReference(frame)
            val callbackMethod = abi.onResult
            val callback = Proxy.newProxyInstance(abi.callback.classLoader, arrayOf(abi.callback)) { self, method, args ->
                when (method) {
                    callbackMethod -> {
                        val value = (args?.singleOrNull() as? String)?.takeIf { it.length <= MAX_EVAL_RESULT_CHARS }
                        owner.get()?.complete(key, value)
                        null
                    }
                    else -> when (method.name) {
                        "equals" -> self === args?.singleOrNull()
                        "hashCode" -> System.identityHashCode(self)
                        "toString" -> "CemExecCallback"
                        else -> null
                    }
                }
            }
            val timeout = Runnable {
                if (pending.remove(key) != null && continuation.isActive) continuation.resume(null)
            }
            check(ui.postDelayed(timeout, timeoutMillis))
            continuation.invokeOnCancellation { ui.removeCallbacks(timeout) }
            ui.post {
                if (!running || pending[key] == null || frameRef.get() == null) {
                    ui.removeCallbacks(timeout)
                    if (pending.remove(key) != null && continuation.isActive) continuation.resume(null)
                    return@post
                }
                try {
                    abi.execute.invoke(frame, script, callback)
                } catch (_: Exception) {
                    ui.removeCallbacks(timeout)
                    if (pending.remove(key) != null && continuation.isActive) continuation.resume(null)
                } catch (_: LinkageError) {
                    ui.removeCallbacks(timeout)
                    if (pending.remove(key) != null && continuation.isActive) continuation.resume(null)
                }
            }
        }
    }

    private fun complete(key: Any, value: String?) {
        ui.post {
            try {
                pending.remove(key)?.invoke(value)
            } catch (_: Exception) {
                onFailure("callback", "NONE")
            }
        }
    }

    /** Coroutine callers post; hook callbacks already run on the UI thread. */
    private fun closeDocumentAsync(contents: ContentsEntry) {
        if (Looper.myLooper() === ui.looper) closeDocument(contents) else ui.post { closeDocument(contents) }
    }

    private fun closeDocument(contents: ContentsEntry) {
        if (Looper.myLooper() !== ui.looper) {
            ui.post { closeDocument(contents) }
            return
        }
        val doc = synchronized(lock) {
            val current = contents.doc ?: return
            if (current.closed) return
            current.closed = true
            contents.doc = null
            documents = (documents - 1).coerceAtLeast(0)
            current
        }
        doc.pump?.cancel()
        doc.pump = null
        val frame = frameNow(contents)
        if (frame != null) {
            for (state in doc.endpoints.values) {
                if (!state.installed) continue
                // Best effort: drop the channel so a later document in the same world cannot
                // reuse it. The runtime revokes the document independently below.
                fireAndForget(frame, ChromeExecScripts.cleanupScript(state.channel))
            }
        }
        scope.launch {
            runCatching { client.closeRuntimeDocument(session, contents.tab.profile, contents.frame, doc.id) }
        }
        report("exec_doc", "result=closed;endpoints=${doc.endpoints.size}")
    }

    private fun fireAndForget(frame: Any, script: String) {
        val callbackMethod = abi.onResult
        val callback = Proxy.newProxyInstance(abi.callback.classLoader, arrayOf(abi.callback)) { self, method, _ ->
            when (method) {
                callbackMethod -> null
                else -> when (method.name) {
                    "equals" -> false
                    "hashCode" -> System.identityHashCode(self)
                    "toString" -> "CemExecCallback"
                    else -> null
                }
            }
        }
        runCatching { abi.execute.invoke(frame, script, callback) }
    }

    private fun closeContents(contents: ContentsEntry?) {
        if (contents == null) return
        closeDocument(contents)
        contents.contents?.let {
            contentsEntries.remove(it)
            mainFrames.remove(it)
        }
        if (contents.tab.contents === contents) contents.tab.contents = null
    }

    private fun abandon(contents: ContentsEntry, doc: DocumentState) {
        synchronized(lock) {
            if (doc.closed) return
            doc.closed = true
            if (contents.doc === doc) contents.doc = null
            documents = (documents - 1).coerceAtLeast(0)
        }
    }

    private fun onFailure(stage: String, code: String) {
        report("exec_failed", "stage=$stage;code=$code")
        consecutiveFailures++
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) stop("repeated_failure")
    }

    private fun isSupportedUrl(value: String): Boolean = try {
        if (value.length !in 1..8_192) false else {
            val uri = java.net.URI(value)
            (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank() && uri.userInfo == null
        }
    } catch (_: Exception) {
        false
    }

    private fun guarded(reason: String, block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            stop(reason)
        } catch (_: LinkageError) {
            stop(reason)
        }
    }

    private fun stop(reason: String) {
        if (Looper.myLooper() !== ui.looper) {
            ui.post { stop(reason) }
            return
        }
        if (!running && hooks.isEmpty()) return
        running = false
        ui.removeCallbacksAndMessages(null)
        for (contents in contentsEntries.values.toList()) closeDocument(contents)
        contentsEntries.clear()
        tabs.clear()
        profiles.clear()
        mainFrames.clear()
        pending.clear()
        scope.coroutineContext[Job]?.cancel()
        cleanup.launch { runCatching { client.closeRuntimeSession(session) } }
        var failed = false
        for (handle in hooks.asReversed()) {
            try {
                handle.unhook()
            } catch (_: Exception) {
                failed = true
            } catch (_: LinkageError) {
                failed = true
            }
        }
        hooks.clear()
        report("exec_host", "result=${if (failed) "unhook_failed" else "removed"};reason=$reason")
    }

    companion object {
        private const val MAX_TABS = 16
        private const val MAX_DOCUMENTS = 8
        private const val MAX_REQUESTS_PER_PUMP = 8
        private const val MAX_EVENTS_PER_PUMP = 32
        private const val MAX_EVAL_RESULT_CHARS = 512 * 1024
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val EVAL_TIMEOUT_MILLIS = 3_000L
        private const val INSTALL_TIMEOUT_MILLIS = 10_000L
        private const val SCRIPT_TIMEOUT_MILLIS = 10_000L
        private const val PUMP_ACTIVE_DELAY_MILLIS = 40L
        private const val PUMP_IDLE_DELAY_MILLIS = 300L
        private val CODE = Regex("[A-Za-z0-9_:]{1,64}")

        /**
         * Starts only for a resolver-SUPPORTED host on the exact signed build. Menu and native
         * execution stay independent: a menu failure never stops this host, and enabling this
         * host never inserts menu items.
         */
        fun start(
            module: XposedModule,
            loader: ClassLoader,
            profile: HostAnchorProfile,
            client: ChromeManagerClient,
            report: (String, String) -> Unit,
        ) {
            try {
                // Bindings construction itself proves every pinned anchor for this build.
                val host = ChromeExecHost(Chrome158Bindings(loader, profile), module, client, report)
                host.start()
            } catch (_: Exception) {
                report("exec_host", "result=bindings_failed")
            } catch (_: LinkageError) {
                report("exec_host", "result=bindings_failed")
            }
        }
    }
}
