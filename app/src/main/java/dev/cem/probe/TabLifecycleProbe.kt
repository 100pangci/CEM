package dev.cem.probe

import android.app.Application
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Build-pinned, bounded observation of the lab fixture. Never invokes navigation or JS. */
internal class TabLifecycleProbe private constructor(
    private val module: XposedModule,
    loader: ClassLoader,
    private val report: (String, String) -> Unit,
) {
    private val tabClass = loader.resolve("org.chromium.chrome.browser.tab.TabImpl")
    private val contentsClass = loader.resolve("org.chromium.content_public.browser.WebContents")
    private val proxyClass = loader.resolve("org.chromium.content.browser.webcontents.WebContentsObserverProxy")
    private val navigationClass = loader.resolve("org.chromium.content_public.browser.NavigationHandle")
    private val show = tabClass.getMethod("show", Int::class.javaPrimitiveType).exact(Void.TYPE)
    private val getContents = tabClass.getMethod("getWebContents").exact(contentsClass)
    private val getTitle = tabClass.getMethod("getTitle").exact(String::class.java)
    private val isIncognito = tabClass.getMethod("isIncognito").exact(Boolean::class.javaPrimitiveType!!)
    private val proxyFrom = proxyClass.getMethod("getFromWebContents", contentsClass).exact(proxyClass, static = true)
    private val titleSet = proxyClass.getMethod("titleWasSet", String::class.java).exact(Void.TYPE)
    private val finish = proxyClass.getMethod("didFinishNavigationInPrimaryMainFrame", navigationClass).exact(Void.TYPE)
    private val looper = Looper.getMainLooper()
    private val handler = Handler(looper)
    private val timeout = Runnable { stop("timeout") }
    private val hooks = mutableListOf<HookHandle>()
    private val recent = mutableListOf<ObservedTab>()
    private var nextToken = 0
    private var eventCount = 0
    private var running = false

    private class ObservedTab(tab: Any, val token: Int) {
        val ref = WeakReference(tab)
        var contents: WeakReference<Any>? = null
        var contentsToken = 0
    }

    private fun start() {
        require(Looper.myLooper() == looper)
        try {
            after(show) { receiver, _ -> onShown(receiver) }
            after(titleSet) { receiver, arg -> FixtureTitle.match(arg)?.let { onProxy(receiver, "fixture_document", it) } }
            after(finish) { receiver, _ -> onProxy(receiver, "navigation_finished", null) }
            running = true
            check(handler.postDelayed(timeout, 90_000))
            report("lifecycle_probe", "result=armed")
        } catch (error: Exception) {
            stop("setup_failed")
            throw error
        } catch (error: LinkageError) {
            stop("setup_failed")
            throw error
        }
    }

    private fun after(method: Method, block: (Any, Any?) -> Unit) {
        hooks += module.hook(method).setExceptionMode(ExceptionMode.PROTECTIVE).intercept { chain ->
            val result = chain.proceed()
            if (running && Looper.myLooper() == looper) {
                try {
                    chain.thisObject?.let { receiver -> block(receiver, chain.args.firstOrNull()) }
                } catch (_: Exception) {
                    stop("observation_failed")
                } catch (_: LinkageError) {
                    stop("linkage_error")
                }
            }
            result
        }
    }

    private fun onShown(tab: Any) {
        if (isIncognito.invoke(tab) != false) return
        recent.removeAll { it.ref.get() == null }
        val old = recent.indexOfFirst { it.ref.get() === tab }
        val entry = if (old == -1) ObservedTab(tab, ++nextToken) else recent.removeAt(old)
        if (recent.size == 8) recent.removeAt(0)
        recent.add(entry)
        val fixture = FixtureTitle.match(getTitle.invoke(tab)) ?: return
        val contents = getContents.invoke(tab) ?: return
        logEntry(entry, contents, "tab_shown", fixture)
    }

    private fun onProxy(proxy: Any, kind: String, knownTitle: FixtureTitle?) {
        for (i in recent.indices.reversed()) {
            val entry = recent[i]
            val tab = entry.ref.get() ?: continue
            val contents = getContents.invoke(tab) ?: continue
            if (proxyFrom.invoke(null, contents) !== proxy) continue
            val fixture = knownTitle ?: FixtureTitle.match(getTitle.invoke(tab)) ?: return
            logEntry(entry, contents, kind, fixture)
            return
        }
    }

    private fun logEntry(entry: ObservedTab, contents: Any, kind: String, fixture: FixtureTitle) {
        if (entry.contents?.get() !== contents) {
            entry.contents = WeakReference(contents)
            entry.contentsToken = ++nextToken
        }
        report("tab_lifecycle", "kind=$kind;fixture=${fixture.fixture};stage=${fixture.stage};tab=${entry.token};contents=${entry.contentsToken}")
        if (++eventCount >= 32) stop("event_limit")
    }

    private fun stop(reason: String) {
        running = false
        handler.removeCallbacks(timeout)
        recent.clear()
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
        report("lifecycle_probe", "result=${if (failed) "unhook_failed" else "removed"};reason=$reason")
    }

    companion object {
        private const val VERSION = "158.0.8127.42"
        private const val VERSION_CODE = 812704204L
        private const val SIGNER = "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83"

        @Suppress("DEPRECATION")
        fun observe(app: Application, module: XposedModule, loader: ClassLoader, report: (String, String) -> Unit) {
            val pm = app.packageManager
            val info = pm.getPackageInfo(ProbeScope.STABLE, 0)
            if (info.longVersionCode != VERSION_CODE || info.versionName != VERSION || !Process.is64Bit() ||
                !pm.hasSigningCertificate(ProbeScope.STABLE, SIGNER.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), PackageManager.CERT_INPUT_SHA256)
            ) {
                report("lifecycle_probe", "result=unsupported_build")
                return
            }
            TabLifecycleProbe(module, loader, report).start()
        }

        private fun ClassLoader.resolve(name: String): Class<*> = Class.forName(name, false, this)
        private fun Method.exact(result: Class<*>, static: Boolean = false): Method = apply {
            check(returnType === result && Modifier.isStatic(modifiers) == static && Modifier.isPublic(modifiers))
        }
    }
}
