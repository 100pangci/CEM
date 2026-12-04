package dev.cem.runtime.worker

/**
 * Host-provided script source for one worker attempt.
 *
 * This is the only integration point with the platform/runtime layer. The
 * resolver must read the exact, already committed installation snapshot that
 * [request] refers to and must not consult an extension-supplied path, the
 * network, an uncommitted staging directory or ambient filesystem state.
 *
 * [resolve] is called while the [WorkerManager] monitor is held (from
 * [WorkerBackend.create]'s subsequent `start` call), so it must return cached,
 * bounded bytes without blocking I/O. Returning `null` means the source is
 * unavailable; throwing means resolution failed. Both are reported through
 * [WorkerListener.onStartFailed] and follow the manager's normal retry policy.
 */
internal fun interface WorkerSourceResolver {
    fun resolve(request: WorkerLaunch): WorkerScript?
}

/** Performs bounded snapshot I/O before an event enters WorkerManager's monitor. */
internal interface WorkerSnapshotPreparer : WorkerSourceResolver {
    fun prepare(extension: dev.cem.runtime.install.InstalledExtension): Boolean
    fun invalidateExtension(extensionId: String)
}

/** Reads one canonical extension-relative path from the same committed installation as the entry. */
internal fun interface WorkerModuleResolver {
    fun resolve(canonicalPath: String): ByteArray?
}

/** Immutable entry bytes and an optional, revision-bound local module source. */
internal class WorkerScript(
    bytes: ByteArray,
    val name: String,
    val isModule: Boolean = false,
    val moduleResolver: WorkerModuleResolver? = null,
    moduleSources: Map<String, ByteArray> = emptyMap(),
) {
    private val sourceBytes = bytes.also {
        require(it.size <= MAX_SOURCE_BYTES) { "worker script is too large" }
    }.copyOf()
    private val moduleSourceBytes = run {
        require(isModule || moduleSources.isEmpty()) { "classic workers cannot have module sources" }
        require(moduleSources.size <= MAX_MODULES) { "worker module graph has too many files" }
        require(moduleSources.values.sumOf { it.size.toLong() } <= MAX_MODULE_GRAPH_BYTES) {
            "worker module graph is too large"
        }
        moduleSources.mapValues { (_, source) -> source.copyOf() }
    }
    val bytes: ByteArray get() = sourceBytes.copyOf()
    val byteCount: Int get() = sourceBytes.size

    init {
        require(name.length in 1..MAX_NAME_CHARS) { "worker script name is invalid" }
        require(name.none(Char::isISOControl)) { "worker script name contains controls" }
        require(isModule || moduleResolver == null) { "classic workers cannot have a module resolver" }
    }

    /** A defensive snapshot for a bounded cross-process worker source handoff. */
    fun moduleSourcesSnapshot(): Map<String, ByteArray> =
        moduleSourceBytes.mapValues { (_, source) -> source.copyOf() }

    fun resolveModule(canonicalPath: String): ByteArray? = moduleResolver?.resolve(canonicalPath)

    override fun toString(): String = "WorkerScript(name=$name, bytes=$byteCount)"

    companion object {
        const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024
        const val MAX_MODULES: Int = 128
        const val MAX_MODULE_GRAPH_BYTES: Long = 2L * 1024 * 1024
        const val MAX_NAME_CHARS: Int = 128
    }
}

/**
 * Low-level isolated engine abstraction. Production uses [NativeWorkerEngine];
 * JVM tests inject deterministic fakes.
 *
 * Threading contract follows [WorkerBackend]:
 * - [open] is called while the manager monitor is held and must return quickly
 *   without invoking [WorkerListener] synchronously.
 * - [WorkerEngineHandle.start] may invoke listener callbacks synchronously.
 * - [WorkerEngineHandle.terminate] is idempotent and must not join or otherwise
 *   wait for backend threads while the manager monitor is held.
 */
internal interface WorkerEngine {
    /** False when the native library cannot be loaded on this device. */
    val isAvailable: Boolean

    fun open(
        request: WorkerLaunch,
        script: WorkerScript,
        listener: WorkerListener,
    ): WorkerEngineHandle
}

/** One engine attempt. */
internal interface WorkerEngineHandle {
    fun start()
    fun deliver(eventId: Long, event: WorkerEvent)
    fun terminate()
}

/** Restricted owner-process API bridge for one authenticated worker launch. */
internal interface WorkerApiBridge {
    /** JSON surface containing only methods currently registered and granted to this worker. */
    fun describe(request: WorkerLaunch): String

    /** Dispatches a bounded API request through the authoritative ExtensionRuntime. */
    fun dispatch(request: WorkerLaunch, rawRequest: String): String
}

/** Optional capability implemented by backends that can cross the isolated-process boundary. */
internal interface WorkerApiBackend {
    fun bindApiBridge(bridge: WorkerApiBridge?)
}

internal object WorkerApiLimits {
    const val MAX_REQUEST_BYTES = 65_536
    const val MAX_REPLY_BYTES = 262_144
    const val MAX_SURFACE_CHARS = 16_384
    const val MAX_EVENT_PAYLOAD_CHARS = 65_536
    const val RESPONSE_TIMEOUT_MILLIS = 6_000L
}

/**
 * Production factory. Returns `null` when `libcem_worker.so` is unavailable so
 * platforms can report an explicit "no JS worker capability" state instead of
 * pretending a worker started.
 */
internal object WorkerBackends {
    fun native(sources: WorkerSourceResolver): WorkerBackend? =
        if (NativeWorkerEngine.isAvailable) NativeWorkerBackend(sources) else null
}
