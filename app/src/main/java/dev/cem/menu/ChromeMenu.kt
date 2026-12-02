package dev.cem.menu

import android.app.Activity
import android.app.Application
import android.util.Log
import dev.cem.host.discovery.AdapterProfile
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * Phase 1.5 Chrome 158 native app-menu adapter.
 *
 * Only the app-menu item and its click callback are touched. It does not install transports, alter
 * DevTools authentication, weaken CSP/CORS, or execute page JavaScript. Every entry point is
 * pinned to the audited Chrome build; unknown builds and shapes stay inert.
 */
internal object ChromeMenu {
    /**
     * Wires the native app-menu item. Call once after the Chrome split ClassLoader is available.
     *
     * @param openPanel runs on the Chrome main thread with the current Activity and optional Web Store ID.
     * @param enabledCount cached manager count; null means unknown and produces no count suffix.
     * @param onStatus receives only bounded protocol enums, never exception text or host objects.
     * @return true when the hooks were installed and the adapter is armed.
     */
    fun install(
        app: Application,
        module: XposedModule,
        loader: ClassLoader,
        profile: AdapterProfile,
        openPanel: (Activity, String?) -> Unit,
        enabledCount: () -> Int?,
        onStatus: (ChromeMenuStatus, ChromeMenuError?) -> Unit,
    ): Boolean {
        val sink = MenuStatusSink(onStatus)
        when (ChromeMenuGate.check(app, profile)) {
            MenuBuildGate.NOT_INSTALLED -> {
                sink.report(ChromeMenuStatus.NOT_INSTALLED)
                return false
            }
            MenuBuildGate.UNSUPPORTED -> {
                sink.report(ChromeMenuStatus.UNSUPPORTED)
                return false
            }
            MenuBuildGate.INSTALLED -> Unit
        }

        val bindings = try {
            Chrome158MenuBindings(loader, profile.menu)
        } catch (exception: Exception) {
            logMenuFailure(module, "binding_failure", exception)
            sink.report(ChromeMenuStatus.UNSUPPORTED, ChromeMenuError.BINDINGS)
            return false
        } catch (exception: LinkageError) {
            logMenuFailure(module, "binding_failure", exception)
            sink.report(ChromeMenuStatus.UNSUPPORTED, ChromeMenuError.BINDINGS)
            return false
        }
        return Chrome158MenuController(module, bindings, openPanel, enabledCount, sink).install()
    }
}

/**
 * Temporary bounded diagnostics: fixed tag plus the exception class and the first source line in
 * this package, skipping the shared MenuShapes helper so the caller is reported. The exception
 * message, host objects, and user data are never logged.
 */
private fun logMenuFailure(module: XposedModule, event: String, exception: Throwable) {
    val frames = exception.stackTrace
        .filter { it.className.startsWith("dev.cem.menu.") }
    val frame = frames.firstOrNull { it.className != MenuShapes::class.java.name }
        ?: frames.firstOrNull()
    module.log(
        Log.INFO,
        "CEMMenu",
        "$event;type=${exception.javaClass.simpleName};" +
            "at=${frame?.className?.substringAfterLast('.')};line=${frame?.lineNumber}",
    )
}

private class Chrome158MenuController(
    private val module: XposedModule,
    private val bindings: Chrome158MenuBindings,
    private val openPanel: (Activity, String?) -> Unit,
    private val enabledCount: () -> Int?,
    private val status: MenuStatusSink,
) {
    private val lock = Any()
    private val handles = mutableListOf<HookHandle>()
    private val delegateHooks = HashMap<Class<*>, HookHandle>()
    private val insertedActivities: MutableMap<Activity, WeakReference<Any>> =
        Collections.synchronizedMap(WeakHashMap())
    private var installed = false

    private fun markNotInserted(activity: Activity) {
        insertedActivities.remove(activity)
    }

    private fun clearInserted() {
        insertedActivities.clear()
    }

    fun install(): Boolean = synchronized(lock) {
        if (installed) return true
        try {
            handles += module.hook(bindings.menuAction)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val id = chain.args.firstOrNull() as? Int
                        ?: return@intercept chain.proceed()
                    val activity = chain.thisObject as? Activity
                        ?: return@intercept chain.proceed()
                    // Only consume the id when this activity's most recent menu build actually
                    // received CEM's item. On an id collision or a skipped menu, Chrome handles it.
                    val delegate = insertedActivities[activity]
                    if (!shouldConsumeMenuAction(id, delegate != null)) return@intercept chain.proceed()
                    try {
                        val tab = delegate?.get()?.let(bindings::tab)
                        if (tab != null && bindings.tabIsIncognito(tab)) return@intercept true
                        val storeId = tab?.let { runCatching { bindings.storePageId(it) }.getOrNull() }
                        openPanel(activity, storeId)
                        status.report(ChromeMenuStatus.CLICKED)
                    } catch (exception: Exception) {
                        logMenuFailure(module, "click_failure", exception)
                        status.report(ChromeMenuStatus.FAILED, ChromeMenuError.HOOK)
                    } catch (exception: LinkageError) {
                        logMenuFailure(module, "click_failure", exception)
                        status.report(ChromeMenuStatus.FAILED, ChromeMenuError.HOOK)
                    }
                    true
                }

            handles += module.hook(bindings.createDelegate)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    if (result != null) {
                        try {
                            armDelegate(result.javaClass)
                        } catch (exception: MenuBindingMismatch) {
                            logMenuFailure(module, "arm_failure", exception)
                            status.report(ChromeMenuStatus.UNSUPPORTED, ChromeMenuError.BINDINGS)
                        } catch (exception: Exception) {
                            logMenuFailure(module, "arm_failure", exception)
                            status.report(ChromeMenuStatus.FAILED, ChromeMenuError.HOOK)
                        } catch (exception: LinkageError) {
                            logMenuFailure(module, "arm_failure", exception)
                            status.report(ChromeMenuStatus.FAILED, ChromeMenuError.HOOK)
                        }
                    }
                    result
                }

            installed = true
            status.report(ChromeMenuStatus.ARMED)
            true
        } catch (exception: Exception) {
            logMenuFailure(module, "install_failure", exception)
            removeHooks()
            status.report(ChromeMenuStatus.FAILED, ChromeMenuError.HOOK)
            false
        } catch (exception: LinkageError) {
            logMenuFailure(module, "install_failure", exception)
            removeHooks()
            status.report(ChromeMenuStatus.FAILED, ChromeMenuError.HOOK)
            false
        }
    }

    private fun armDelegate(delegateClass: Class<*>): Unit = synchronized(lock) {
        if (delegateClass in delegateHooks) return@synchronized
        val buildList = bindings.buildListMethod(delegateClass)
        val handle = module.hook(buildList)
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val result = chain.proceed()
                try {
                    inject(chain.thisObject, result)
                } catch (exception: MenuBindingMismatch) {
                    clearInserted()
                    logMenuFailure(module, "inject_failure", exception)
                    status.report(ChromeMenuStatus.UNSUPPORTED, ChromeMenuError.BINDINGS)
                } catch (exception: Exception) {
                    clearInserted()
                    logMenuFailure(module, "inject_failure", exception)
                    status.report(ChromeMenuStatus.FAILED, ChromeMenuError.HOOK)
                } catch (exception: LinkageError) {
                    clearInserted()
                    logMenuFailure(module, "inject_failure", exception)
                    status.report(ChromeMenuStatus.FAILED, ChromeMenuError.HOOK)
                }
                result
            }
        delegateHooks[delegateClass] = handle
    }

    private fun inject(delegate: Any, result: Any?) {
        val list = result ?: throw MenuBindingMismatch("model list missing")
        val activity = bindings.activity(delegate)
            ?: throw MenuBindingMismatch("delegate activity missing")
        val tab = bindings.tab(delegate)
        val incognito = tab != null && bindings.tabIsIncognito(tab)
        val existing = bindings.existingIds(list) ?: throw MenuBindingMismatch("item shape")
        when (val decision = decideInsertion(tab != null, incognito, existing)) {
            is InsertionDecision.Insert -> {
                val chinese = bindings.isChinese(delegate)
                val title = try {
                    MenuSpec.title(enabledCount(), chinese)
                } catch (_: Exception) {
                    MenuSpec.title(null, chinese)
                } catch (_: LinkageError) {
                    MenuSpec.title(null, chinese)
                }
                val item = bindings.buildItem(delegate, title)
                // Insert at the top so the entry is visible without scrolling.
                // The toolbar appears below this row on the tested layout.
                // The relative order of Chrome's existing items is preserved.
                bindings.addItem(list, 0, item)
                insertedActivities[activity] = WeakReference(delegate)
                status.report(ChromeMenuStatus.INSERTED)
            }
            is InsertionDecision.Skip -> {
                markNotInserted(activity)
                when (decision.reason) {
                    InsertionSkip.NO_TAB, InsertionSkip.INCOGNITO -> Unit
                    InsertionSkip.ID_CONFLICT ->
                        status.report(ChromeMenuStatus.ID_CONFLICT, ChromeMenuError.ID_CONFLICT)
                }
            }
        }
    }

    private fun removeHooks() {
        handles.forEach { handle ->
            try {
                handle.unhook()
            } catch (_: Exception) {
                // Best effort; the adapter is already failed closed.
            } catch (_: LinkageError) {
                // Same as above.
            }
        }
        handles.clear()
        delegateHooks.values.forEach { handle ->
            try {
                handle.unhook()
            } catch (_: Exception) {
                // Same as above.
            } catch (_: LinkageError) {
                // Same as above.
            }
        }
        delegateHooks.clear()
    }
}
