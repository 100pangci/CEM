package dev.cem.runtime.platform

import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallPaths
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.worker.ScheduledTask
import dev.cem.runtime.worker.WorkerSnapshotPreparer
import dev.cem.runtime.worker.WorkerBackend
import dev.cem.runtime.worker.WorkerApiBackend
import dev.cem.runtime.worker.WorkerApiBridge
import dev.cem.runtime.worker.WorkerClock
import dev.cem.runtime.worker.WorkerDispatchRejection
import dev.cem.runtime.worker.WorkerDispatchResult
import dev.cem.runtime.worker.WorkerEvent
import dev.cem.runtime.worker.WorkerInstance
import dev.cem.runtime.worker.WorkerLaunch
import dev.cem.runtime.worker.WorkerListener
import dev.cem.runtime.worker.WorkerLimits
import dev.cem.runtime.worker.WorkerManager
import dev.cem.runtime.worker.WorkerRegistration
import dev.cem.runtime.worker.WorkerRegistrationRejection
import dev.cem.runtime.worker.WorkerRegistrationResult
import dev.cem.runtime.worker.WorkerScheduler
import dev.cem.runtime.worker.WorkerSnapshot
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Platform-owned adapter around the host-independent [WorkerManager].
 *
 * The manager continues to own the lifecycle state machine. This wrapper adds:
 * - an injected backend (the production default fails closed instead of pretending a worker ran);
 * - a monotonic clock and a daemon timer source suitable for an Android process;
 * - a resolver that derives a service-worker entry point only from the committed installation
 *   snapshot and only when the manifest is fully understood by the installer.
 *
 * No extension code is executed here. A real JavaScript backend must be supplied explicitly by
 * the worker backend workstream; until then every worker start reports
 * `WORKER_BACKEND_UNAVAILABLE`.
 */
internal class WorkerPlatform(
    private val backend: WorkerBackend = UnavailableWorkerBackend,
    clock: WorkerClock = SteadyWorkerClock,
    private val scheduler: WorkerScheduler = ExecutorWorkerScheduler(),
    private val resolver: (InstalledExtension) -> String? = BackgroundWorkerResolver::resolve,
    private val sourcePreparer: WorkerSnapshotPreparer? = null,
    val nowMillis: () -> Long = System::currentTimeMillis,
    limits: WorkerLimits = WorkerLimits(),
) : AutoCloseable {
    private val manager = WorkerManager(backend, clock, scheduler, limits)
    @Volatile private var closed = false

    /** Resolves the trusted, normalized service-worker path from the committed revision. */
    @Synchronized
    fun entryPoint(extension: InstalledExtension): String? {
        if (closed) return null
        return try {
            resolver(extension)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun register(registration: WorkerRegistration): WorkerRegistrationResult {
        if (closed) return WorkerRegistrationResult.Rejected(WorkerRegistrationRejection.MANAGER_CLOSED)
        return manager.register(registration)
    }

    @Synchronized
    fun unregister(installation: InstallationRef, profile: ProfileKey): Boolean {
        if (closed) return false
        return manager.unregister(installation, profile)
    }

    @Synchronized
    fun unregisterProfile(profile: ProfileKey): Int {
        if (closed) return 0
        return manager.unregisterProfile(profile)
    }

    @Synchronized
    fun dispatch(
        installation: InstallationRef,
        profile: ProfileKey,
        event: WorkerEvent,
    ): WorkerDispatchResult {
        if (closed) return WorkerDispatchResult.Rejected(WorkerDispatchRejection.MANAGER_CLOSED)
        return manager.dispatch(installation, profile, event)
    }

    @Synchronized
    fun retry(installation: InstallationRef, profile: ProfileKey): Boolean {
        if (closed) return false
        return manager.retry(installation, profile)
    }

    @Synchronized
    fun keepAlive(installation: InstallationRef, profile: ProfileKey): Boolean {
        if (closed) return false
        return manager.keepAlive(installation, profile)
    }

    @Synchronized
    fun snapshot(installation: InstallationRef, profile: ProfileKey): WorkerSnapshot? {
        if (closed) return null
        return manager.snapshot(installation, profile)
    }

    fun requiresSourcePreparation(): Boolean = sourcePreparer != null

    /** Installs the owner runtime's authority-checked API bridge when the backend supports it. */
    @Synchronized
    fun bindApiBridge(bridge: WorkerApiBridge) {
        if (!closed) (backend as? WorkerApiBackend)?.bindApiBridge(bridge)
    }

    /** Snapshot reads happen before the manager monitor and native engine thread are entered. */
    fun prepare(extension: InstalledExtension): Boolean =
        !closed && (sourcePreparer?.prepare(extension) ?: true)

    @Synchronized
    fun invalidateExtension(extensionId: String) {
        sourcePreparer?.invalidateExtension(extensionId)
    }

    /** Uses the same bounded timer thread; callbacks never execute under the platform monitor. */
    @Synchronized
    fun schedule(delayMillis: Long, action: () -> Unit): ScheduledTask? =
        if (closed) null else scheduler.schedule(delayMillis, action)

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        manager.close()
        runCatching { backend.close() }
        (scheduler as? AutoCloseable)?.let { runCatching { it.close() } }
    }
}

/**
 * Production-safe backend: a start attempt is reported as rejected, never as a successful worker.
 * No JavaScript engine, WebView, Chrome service-worker host or Android hook exists here.
 */
internal object UnavailableWorkerBackend : WorkerBackend {
    override fun create(request: WorkerLaunch, listener: WorkerListener): WorkerInstance =
        object : WorkerInstance {
            override fun start() {
                listener.onStartFailed("WORKER_BACKEND_UNAVAILABLE")
            }

            override fun deliver(eventId: Long, event: WorkerEvent) = Unit

            override fun terminate() = Unit
        }
}

/** Monotonic, non-negative millisecond source that does not depend on wall-clock changes. */
internal object SteadyWorkerClock : WorkerClock {
    override fun nowMillis(): Long = (System.nanoTime() / 1_000_000L).coerceAtLeast(0L)
}

/**
 * Daemon-backed timer source for [WorkerManager].
 *
 * The executor is created lazily on the first scheduled timer, so a runtime that never dispatches
 * a worker event creates no thread. A timer callback is isolated: a backend exception is swallowed
 * because the manager revalidates attempt identity inside every callback.
 */
internal class ExecutorWorkerScheduler(
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "cem-worker-timer").apply { isDaemon = true }
    },
    private val ownsExecutor: Boolean = true,
) : WorkerScheduler, AutoCloseable {
    private val lock = Any()
    private var closed = false

    override fun schedule(delayMillis: Long, action: () -> Unit): ScheduledTask {
        require(delayMillis >= 0L) { "delay must not be negative" }
        synchronized(lock) {
            if (closed) return ScheduledTask { }
            val future = executor.schedule(
                {
                    try {
                        action()
                    } catch (_: Throwable) {
                        // A timer fault must not kill the shared scheduler; the manager validates
                        // the attempt on entry, so losing one callback is a bounded failure.
                    }
                },
                delayMillis,
                TimeUnit.MILLISECONDS,
            )
            return ScheduledTask { future.cancel(false) }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            if (ownsExecutor) executor.shutdownNow()
        }
    }
}

/**
 * Derives the MV3 background service-worker entry point from an already validated installation.
 *
 * The installer's compatibility parser has validated the path shape. This resolver additionally
 * refuses manifests whose execution semantics were not understood, and verifies that the resource
 * exists in the immutable snapshot. The returned value is normalized (no leading slash) and is
 * trusted metadata for the worker backend; it is never accepted from extension payloads.
 */
internal object BackgroundWorkerResolver {
    private const val MAX_ENTRY_POINT_CHARS = 128

    fun resolve(extension: InstalledExtension): String? {
        val compatibility = extension.compatibility ?: return null
        if (compatibility.hasUnknownTopLevelDeclarations) return null
        if (compatibility.manifestVersion != 3) return null
        val background = compatibility.rawManifest["background"] as? JsonObject ?: return null
        val declared = (background["service_worker"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?: return null
        if (declared.isEmpty() || declared.length > MAX_ENTRY_POINT_CHARS ||
            declared.any { it.isISOControl() }
        ) return null
        val normalized = try {
            InstallPaths.normalizeFilePath(declared.removePrefix("/"), InstallLimits())
        } catch (_: InstallException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        return normalized.takeIf { extension.resourceSize(it) != null }
    }
}
