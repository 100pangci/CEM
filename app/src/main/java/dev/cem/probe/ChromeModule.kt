package dev.cem.probe

import android.app.Application
import android.app.Instrumentation
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import dev.cem.host.Chrome158Host
import dev.cem.host.ChromeExecHost
import dev.cem.host.discovery.AdapterState
import dev.cem.host.discovery.HostAdapterResolution
import dev.cem.host.discovery.HostAdapterResolver
import dev.cem.host.discovery.InstalledChromeReader
import dev.cem.host.discovery.ResolutionError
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

/** Chrome Stable process entry: independent adapter resolution plus guarded historical probes. */
class ChromeModule : XposedModule() {
    @Volatile
    private var isStableBrowser = false
    private val didProbePackage = AtomicBoolean()
    private val didProbeSplit = AtomicBoolean()
    private val startupHook = AtomicReference<HookHandle?>()
    private val hostResolver = AtomicReference<HostAdapterResolver?>()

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
        val resolver = requireNotNull(
            hostResolver.updateAndGet { current ->
                current ?: HostAdapterResolver(InstalledChromeReader(app))
            },
        )
        val splitName = "chrome"
        if (app.applicationInfo.splitNames?.contains(splitName) != true) {
            record("split_probe", "split=$splitName;result=not_installed")
            val resolution = resolver.resolve(chromeSplitLoadable = false)
            reportResolution(resolution)
            diagnostic("manager_setup") { connectManager(app, null, "MISSING", resolution) }
            return
        }
        val loader = try {
            app.createContextForSplit(splitName).classLoader
        } catch (_: PackageManager.NameNotFoundException) {
            record("split_probe", "split=$splitName;result=not_found")
            val resolution = resolver.resolve(chromeSplitLoadable = false)
            reportResolution(resolution)
            diagnostic("manager_setup") { connectManager(app, null, "FAILED", resolution) }
            return
        }
        val resolution = resolver.resolve(chromeSplitLoadable = true)
        reportResolution(resolution)
        diagnostic("manager_setup") { connectManager(app, loader, "AVAILABLE", resolution) }
        record("split_probe", "split=$splitName;result=available")
        observe("chrome_split", loader)
        if (BuildConfig.HOST_LAB_TOKEN.isNotEmpty()) {
            val profile = resolution.hostProfile
            if (resolution.states.host == AdapterState.SUPPORTED && profile != null) {
                diagnostic("host_lab_setup") {
                    Chrome158Host.start(app, this, loader, profile, BuildConfig.HOST_LAB_TOKEN, ::recordHostLab) { observation ->
                        // Do not include identities or Chrome private values in logcat.
                        recordHostLab("host_event", "kind=${observation.javaClass.simpleName}")
                    }
                }
            } else {
                recordHostLab("host_lab", "result=adapter_unsupported")
            }
        } else {
            diagnostic("tab_lifecycle_setup") { TabLifecycleProbe.observe(app, this, loader, ::record) }
        }
    }

    @Suppress("DEPRECATION")
    private fun connectManager(
        app: Application,
        loader: ClassLoader?,
        split: String,
        resolution: HostAdapterResolution,
    ) {
        if (!authenticateChrome(app.packageManager, Process.myUid())) return
        val info = app.packageManager.getPackageInfo(ProbeScope.STABLE, 0)
        val menu = when (resolution.states.menu) {
            AdapterState.SUPPORTED -> "NOT_INSTALLED"
            else -> "UNSUPPORTED"
        }
        val initialStatus = HostStatus(
            apiVersion, info.versionName.orEmpty(), info.longVersionCode, split,
            resolution.adapterId ?: when (resolution.states.host) {
                AdapterState.UNAVAILABLE -> "UNAVAILABLE"
                else -> "UNSUPPORTED"
            },
            menu,
            wireError(resolution, split),
            adapterEvidence = resolution.evidence.wireName,
            adapterStates = mapOf(
                "host" to resolution.states.host.wireName,
                "menu" to resolution.states.menu.wireName,
                "execution" to resolution.states.execution.wireName,
            ),
            cacheState = resolution.cache.wireName,
        )
        val client = ChromeManagerClient(app, moduleApplicationInfo, initialStatus)
        client.start()
        val profile = resolution.profile
        if (BuildConfig.CHROME_EXEC_LAB && loader != null && resolution.states.host == AdapterState.SUPPORTED &&
            profile != null
        ) {
            // Debug-only: independent of the menu adapter. A menu failure never disables
            // execution, and this never inserts menu items.
            diagnostic("exec_host_setup") {
                ChromeExecHost.start(this, loader, profile.host, client, ::recordExecLab)
            }
        }
        if (loader != null && resolution.states.menu == AdapterState.SUPPORTED && profile != null) {
            ChromeMenu.install(app, this, loader, profile, { activity, storeId ->
                ChromeExtensionPanel.show(activity, client, storeId)
            }, { client.enabledCount }) { state, error ->
                record("menu_adapter", "state=${state.wireName};error=${error?.managerCode ?: "none"}")
                client.report { it.copy(menu = state.wireName, lastError = error?.managerCode) }
            }
        }
    }

    /** Bounded logger: only enum names and counters, never exception text or host objects. */
    private fun reportResolution(resolution: HostAdapterResolution) {
        record(
            "host_adapter",
            "host=${resolution.states.host.wireName};menu=${resolution.states.menu.wireName};" +
                "execution=${resolution.states.execution.wireName};evidence=${resolution.evidence.wireName};" +
                "cache=${resolution.cache.wireName};error=${resolution.error.wireName}",
        )
    }

    /**
     * The manager accepts the resolver's bounded error set. Preserve the existing split failure
     * distinction; NOT_INSTALLED itself is not a wire error.
     */
    private fun wireError(resolution: HostAdapterResolution, split: String): String? = when (resolution.error) {
        ResolutionError.NONE -> null
        ResolutionError.NOT_INSTALLED,
        ResolutionError.SPLIT_MISSING -> if (split == "FAILED") "SPLIT_FAILED" else "SPLIT_MISSING"
        else -> resolution.error.wireName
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

    /** Extensions, documents and phases only; never URLs, scripts, storage values or identities. */
    private fun recordExecLab(event: String, fields: String) =
        log(Log.INFO, "CEMProbe", "phase=0.6;event=$event;$fields")

    private fun record(event: String, fields: String) =
        log(Log.INFO, "CEMProbe", "phase=0;event=$event;$fields")
}
