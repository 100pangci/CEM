package dev.cem.probe

import android.app.Application
import android.app.Instrumentation
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import dev.cem.host.Chrome158Bindings
import dev.cem.host.Chrome158Host
import dev.cem.manager.ChromeExtensionPanel
import dev.cem.manager.ChromeManagerClient
import dev.cem.manager.HostStatus
import dev.cem.manager.authenticateChrome
import dev.cem.menu.ChromeMenu
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Chrome Stable process entry: management integration plus guarded historical probes. */
class ChromeModule : XposedModule() {
    @Volatile
    private var isStableBrowser = false
    private val didProbePackage = AtomicBoolean()
    private val didProbeSplit = AtomicBoolean()
    private val startupHook = AtomicReference<HookHandle?>()

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        if (!ProbeScope.acceptsProcess(param.isSystemServer, param.processName)) return
        val api = apiVersion
        if (api < 102) {
            record("module_skipped", "reason=unsupported_api;api=$api")
            return
        }
        isStableBrowser = true
        record("module_loaded", "probe=lifecycle_v3;api=$api;sdk=${Build.VERSION.SDK_INT};is64Bit=${Process.is64Bit()}")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!ProbeScope.acceptsPackage(isStableBrowser, param.packageName, param.isFirstPackage)) return
        if (!didProbePackage.compareAndSet(false, true)) return
        record("package_ready", "scope=stable_browser")
        diagnostic("package_ready") { observe("package_ready", param.classLoader) }
        diagnostic("hook_setup") { armStartupProbe() }
    }

    private fun armStartupProbe() {
        val method = Instrumentation::class.java.getMethod("callApplicationOnCreate", Application::class.java)
        val handle = hook(method).setExceptionMode(ExceptionMode.PROTECTIVE).intercept { chain ->
            // Do not catch, change, or replay the host's startup call.
            val result = chain.proceed()
            diagnostic("application_callback") {
                val app = chain.args.firstOrNull() as? Application
                if (app != null && app.packageName == ProbeScope.STABLE && didProbeSplit.compareAndSet(false, true)) {
                    try {
                        observeChromeSplit(app)
                    } finally {
                        diagnostic("hook_removal") { removeStartupProbe() }
                    }
                }
            }
            result
        }
        startupHook.set(handle)
        if (didProbeSplit.get()) removeStartupProbe()
        else record("startup_hook", "result=armed")
    }

    private fun removeStartupProbe() {
        val handle = startupHook.getAndSet(null) ?: return
        handle.unhook()
        record("startup_hook", "result=removed")
    }

    private fun observeChromeSplit(app: Application) {
        val splitName = "chrome"
        if (app.applicationInfo.splitNames?.contains(splitName) != true) {
            record("split_probe", "split=$splitName;result=not_installed")
            diagnostic("manager_setup") { connectManager(app, null, "MISSING") }
            return
        }
        val loader = try {
            app.createContextForSplit(splitName).classLoader
        } catch (_: PackageManager.NameNotFoundException) {
            record("split_probe", "split=$splitName;result=not_found")
            diagnostic("manager_setup") { connectManager(app, null, "FAILED") }
            return
        }
        diagnostic("manager_setup") { connectManager(app, loader, "AVAILABLE") }
        record("split_probe", "split=$splitName;result=available")
        observe("chrome_split", loader)
        if (BuildConfig.HOST_LAB_TOKEN.isNotEmpty()) {
            diagnostic("host_lab_setup") {
                Chrome158Host.start(app, this, loader, BuildConfig.HOST_LAB_TOKEN, ::recordHostLab) { observation ->
                    // Do not include identities or Chrome private values in logcat.
                    recordHostLab("host_event", "kind=${observation.javaClass.simpleName}")
                }
            }
        } else {
            diagnostic("tab_lifecycle_setup") { TabLifecycleProbe.observe(app, this, loader, ::record) }
        }
    }

    @Suppress("DEPRECATION")
    private fun connectManager(app: Application, loader: ClassLoader?, split: String) {
        if (!authenticateChrome(app.packageManager, Process.myUid())) return
        val info = app.packageManager.getPackageInfo(ProbeScope.STABLE, 0)
        val supported = loader != null && Chrome158Bindings.supports(app)
        val initialStatus = HostStatus(
            apiVersion, info.versionName.orEmpty(), info.longVersionCode, split,
            when { supported -> "CHROME_158"; loader == null -> "UNAVAILABLE"; else -> "UNSUPPORTED" },
            if (supported) "NOT_INSTALLED" else "UNSUPPORTED",
            when {
                split == "MISSING" -> "SPLIT_MISSING"
                split == "FAILED" -> "SPLIT_FAILED"
                !supported -> "UNKNOWN_CHROME_BUILD"
                else -> null
            },
        )
        val client = ChromeManagerClient(app, moduleApplicationInfo, initialStatus)
        client.start()
        if (loader != null && supported) {
            ChromeMenu.install(app, this, loader, { activity, storeId ->
                ChromeExtensionPanel.show(activity, client, storeId)
            }, { client.enabledCount }) { state, error ->
                record("menu_adapter", "state=${state.wireName};error=${error?.managerCode ?: "none"}")
                client.report { it.copy(menu = state.wireName, lastError = error?.managerCode) }
            }
        }
    }

    private fun observe(source: String, loader: ClassLoader) =
        ChromeHostProbe.observe(loader) { name, result ->
            record("class_check", "loader=$source;candidate=$name;result=$result")
        }

    private inline fun diagnostic(stage: String, block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            record("probe_stopped", "stage=$stage;reason=exception")
        } catch (_: LinkageError) {
            record("probe_stopped", "stage=$stage;reason=linkage_error")
        }
    }

    private fun recordHostLab(event: String, fields: String) =
        log(Log.INFO, "CEMProbe", "phase=0.5;event=$event;$fields")

    private fun record(event: String, fields: String) =
        log(Log.INFO, "CEMProbe", "phase=0;event=$event;$fields")
}
