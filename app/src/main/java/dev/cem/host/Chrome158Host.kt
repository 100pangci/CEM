package dev.cem.host

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.cem.host.discovery.HostAdapterCatalog
import dev.cem.host.discovery.HostAnchorProfile
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.UUID

/** Main-thread adapter over the existing Chrome observer proxy. Not a runtime authority. */
internal class Chrome158Host private constructor(
    private val abi: Chrome158Bindings,
    private val module: XposedModule,
    token: String,
    private val report: (String, String) -> Unit,
    private val observe: (HostObservation) -> Unit,
) {
    private val browser = BrowserSessionKey(UUID.randomUUID())
    private val ui = Handler(Looper.getMainLooper())
    private val hooks = mutableListOf<HookHandle>()
    private val tabs = mutableListOf<ObservedTab>()
    private val profiles = mutableListOf<Pair<WeakReference<Any>, HostProfileKey>>()
    private val lab = JavaExecutionLab(abi, ui, token, report)
    private val deadline = SystemClock.elapsedRealtime() + 90_000L
    private var events = 0
    private var running = false

    private class ObservedTab(tab: Any, val key: HostTabKey) {
        val ref = WeakReference(tab)
        var contents: WeakReference<Any>? = null
        var proxy: WeakReference<Any>? = null
        var contentsKey: HostContentsKey? = null
        var admitted = false
        var generation: Any = Any() // Revocation only; not a DocumentKey.
        var executed = false
        fun invalidate() {
            generation = Any()
            executed = false
        }
    }

    private fun start() {
        check(Looper.myLooper() === ui.looper)
        guarded("setup_failed") {
            after(abi.tabShow) { receiver, _ -> discover(receiver) }
            after(abi.tabDestroy) { receiver, _ ->
                val entry = tabs.firstOrNull { it.ref.get() === receiver } ?: return@after
                if (abi.tabDestroyed.invoke(receiver) == true) {
                    tabs.remove(entry)
                    entry.invalidate()
                    if (entry.admitted) emit(HostObservation.TabDestroyed(entry.key))
                }
            }
            after(abi.title) { proxy, args ->
                val route = lab.title(args.firstOrNull()) ?: return@after
                val entry = entryFor(proxy) ?: return@after
                ui.post { guarded("execution_failed") { startFixture(entry, route) } }
            }
            after(abi.startNav) { proxy, _ ->
                scoped(proxy) { entry, key -> entry.invalidate(); emit(HostObservation.NavigationStarted(key)) }
            }
            after(abi.endNav) { proxy, _ ->
                scoped(proxy) { _, key -> emit(HostObservation.NavigationFinished(key)) }
            }
            after(abi.primaryPage) { proxy, _ ->
                scoped(proxy) { entry, key -> entry.invalidate(); emit(HostObservation.PrimaryPageChanged(key)) }
            }
            after(abi.domLoaded) { proxy, _ ->
                scoped(proxy) { _, key -> emit(HostObservation.PrimaryDomLoaded(key)) }
            }
            after(abi.gone) { proxy, _ ->
                scoped(proxy) { entry, key -> entry.invalidate(); emit(HostObservation.RendererTerminated(key)) }
            }
            after(abi.destroyContents) { proxy, _ ->
                val entry = tabs.firstOrNull { it.proxy?.get() === proxy } ?: return@after
                val old = entry.contentsKey
                entry.invalidate()
                entry.contents = null
                entry.proxy = null
                entry.contentsKey = null
                if (entry.admitted && old != null) emit(HostObservation.WebContentsDestroyed(old))
            }
            after(abi.frameCreate) { proxy, args ->
                scoped(proxy) { _, key -> emit(HostObservation.FrameCreated(frame(key, args))) }
            }
            after(abi.frameDelete) { proxy, args ->
                scoped(proxy) { _, key -> emit(HostObservation.FrameDestroyed(frame(key, args))) }
            }
            running = true
            check(ui.postDelayed({ stop("timeout") }, 90_000L))
            report("host_lab", "result=armed")
        }
    }

    private fun after(method: Method, body: (Any, List<Any?>) -> Unit) {
        hooks += module.hook(method).setExceptionMode(ExceptionMode.PROTECTIVE).intercept { chain ->
            val result = chain.proceed()
            if (running && Looper.myLooper() === ui.looper) guarded("observation_failed") {
                if (SystemClock.elapsedRealtime() >= deadline) stop("timeout")
                else chain.thisObject?.let { body(it, chain.args) }
            }
            result
        }
    }

    private fun discover(tab: Any) {
        if (abi.tabPrivate.invoke(tab) != false || abi.tabDestroyed.invoke(tab) != false) return
        if (tabs.isEmpty() && profiles.isNotEmpty()) profiles.removeAll { it.first.get() == null }
        tabs.removeAll { it.ref.get() == null }
        var entry = tabs.firstOrNull { it.ref.get() === tab }
        if (entry == null) {
            val profile = abi.tabProfile.invoke(tab) ?: return
            if (abi.profilePrivate.invoke(profile) != false) return
            val key = profiles.firstOrNull { it.first.get() === profile }?.second ?: run {
                profiles.removeAll { it.first.get() == null }
                if (profiles.size >= 8) return
                HostProfileKey(browser, UUID.randomUUID(), false).also { profiles.add(WeakReference(profile) to it) }
            }
            if (tabs.size >= 16) {
                val index = tabs.indexOfFirst { !it.admitted }
                if (index < 0) return
                tabs.removeAt(index).invalidate()
            }
            entry = ObservedTab(tab, HostTabKey(key, abi.tabId.invoke(tab) as Int, UUID.randomUUID()))
            tabs.add(entry)
        }
        refreshContents(entry, tab)
    }

    private fun refreshContents(entry: ObservedTab, tab: Any): Any? {
        val current = abi.tabContents.invoke(tab)?.takeIf {
            abi.contentsDestroyed.invoke(it) == false && abi.contentsPrivate.invoke(it) == false
        } ?: return null
        if (entry.contents?.get() !== current) {
            val old = entry.contentsKey
            val key = HostContentsKey(entry.key, UUID.randomUUID())
            entry.invalidate()
            entry.contents = WeakReference(current)
            entry.proxy = null
            entry.contentsKey = key
            if (entry.admitted) emit(HostObservation.WebContentsChanged(old, key))
        }
        entry.proxy = abi.proxy.invoke(null, current)?.let(::WeakReference)
        return current
    }

    private fun entryFor(proxy: Any): ObservedTab? {
        for (entry in tabs) {
            if (entry.proxy?.get() === proxy) return entry
            val tab = entry.ref.get() ?: continue
            // A proxy may not exist at show time. Recheck only on a fixture signal.
            refreshContents(entry, tab)
            if (entry.proxy?.get() === proxy) return entry
        }
        return null
    }

    private inline fun scoped(proxy: Any, block: (ObservedTab, HostContentsKey) -> Unit) {
        val entry = tabs.firstOrNull { it.admitted && it.proxy?.get() === proxy } ?: return
        val key = entry.contentsKey ?: return
        block(entry, key)
    }

    private fun frame(contents: HostContentsKey, args: List<Any?>) = HostFrameKey(contents, HostFrameHostId(args[0] as Int, args[1] as Int))

    private fun startFixture(entry: ObservedTab, route: JavaExecutionLab.Route) {
        if (!running || SystemClock.elapsedRealtime() >= deadline || entry !in tabs) return
        val tab = entry.ref.get() ?: return
        val contents = refreshContents(entry, tab) ?: return
        val key = entry.contentsKey ?: return
        val main = abi.mainFrame.invoke(contents) ?: return
        if (entry.executed || !lab.matches(main, route)) return
        if (!entry.admitted) {
            entry.admitted = true
            emit(HostObservation.TabObserved(entry.key))
            emit(HostObservation.WebContentsChanged(null, key))
            report("host_lab", "result=regular_profile_and_main_frame")
        }
        entry.executed = true
        val generation = entry.generation
        lab.run(main, route) {
            running && SystemClock.elapsedRealtime() < deadline && entry in tabs && entry.generation === generation &&
                entry.ref.get()?.let { abi.tabContents.invoke(it) === entry.contents?.get() } == true
        }
    }

    private fun emit(event: HostObservation) {
        if (!running) return
        observe(event)
        if (++events >= 128) stop("event_limit")
    }

    private inline fun guarded(reason: String, block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            stop(reason)
        } catch (_: LinkageError) {
            stop(reason)
        }
    }

    private fun stop(reason: String) {
        if (!running && hooks.isEmpty()) return
        running = false
        ui.removeCallbacksAndMessages(null)
        lab.close()
        tabs.clear()
        profiles.clear()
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
        report("host_lab", "result=${if (failed) "unhook_failed" else "removed"};reason=$reason")
    }

    companion object {
        fun start(
            app: Application,
            module: XposedModule,
            loader: ClassLoader,
            profile: HostAnchorProfile,
            token: String,
            report: (String, String) -> Unit,
            observe: (HostObservation) -> Unit,
        ) {
            require(token.matches(Regex("[0-9a-f]{32}")))
            if (app.packageName != HostAdapterCatalog.PACKAGE) {
                report("host_lab", "result=unsupported_build")
                return
            }
            Chrome158Host(Chrome158Bindings(loader, profile), module, token, report, observe).start()
        }
    }
}
