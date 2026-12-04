package dev.cem.runtime.worker

import java.nio.charset.StandardCharsets

/**
 * Callback surface implemented by [NativeWorkerEngine]'s JNI adapter.
 *
 * Method names and JVM signatures are part of the native ABI:
 * `onStarted()V`, `onStartFailed(String)V`,
 * `onEventSettled(JIString)V`, `onExited(String)V`,
 * `resolveModule(Ljava/lang/String;)[B`.
 */
internal interface NativeWorkerCallback {
    fun onStarted()
    fun onStartFailed(reason: String)
    fun onEventSettled(eventId: Long, outcome: Int, reason: String)
    fun onExited(reason: String)
    fun resolveModule(canonicalPath: String): ByteArray?
    fun dispatchApi(request: String): ByteArray?
}

/**
 * Optional bridge to the independently built `libcem_worker.so`.
 *
 * The native library embeds the pinned QuickJS-NG amalgamation plus the local
 * worker core. It does not load Chromium, Chrome or Android framework code and
 * exposes no network, filesystem or host object to JavaScript. The only JNI
 * resource callback resolves bounded, static module imports through a nonblocking
 * in-memory view of the committed package snapshot; it is not a general host
 * request bridge. Callers must
 * treat [isAvailable] == false as "no JavaScript worker capability"; they must
 * not substitute a success placeholder.
 */
internal object NativeWorkerEngine : WorkerEngine {
    private val loadError: Throwable? = try {
        System.loadLibrary("cem_worker")
        null
    } catch (error: UnsatisfiedLinkError) {
        error
    } catch (error: SecurityException) {
        error
    }

    override val isAvailable: Boolean
        get() = loadError == null

    /** Sanitized load failure for internal diagnostics; null when loaded. */
    val failureReason: String?
        get() = loadError?.let { error ->
            val message = (error.message ?: "").replace('\n', ' ').take(120)
            "${error.javaClass.simpleName}: $message"
        }

    override fun open(
        request: WorkerLaunch,
        script: WorkerScript,
        listener: WorkerListener,
    ): WorkerEngineHandle = open(request, script, listener, "", null)

    fun open(
        request: WorkerLaunch,
        script: WorkerScript,
        listener: WorkerListener,
        apiSurfaceJson: String,
        apiDispatcher: ((String) -> ByteArray?)?,
    ): WorkerEngineHandle {
        check(isAvailable) { failureReason ?: "libcem_worker is unavailable" }
        return NativeWorkerHandle(script, listener, apiSurfaceJson, apiDispatcher)
    }

    // Instance methods on this object; JNI names must stay in sync with
    // native/worker/src/worker_jni.cc and native/worker/cem_worker.map.
    external fun nativeCreate(
        source: ByteArray,
        sourceName: ByteArray,
        isModule: Boolean,
        apiSurface: ByteArray,
        callback: NativeWorkerCallback,
    ): Long

    external fun nativeStart(handle: Long)

    external fun nativeDeliver(
        handle: Long,
        eventId: Long,
        eventName: ByteArray,
        payload: ByteArray,
    ): Int

    external fun nativeTerminate(handle: Long)

    external fun nativeRelease(handle: Long)

    private const val DELIVERY_ACCEPTED = 0
    private const val DELIVERY_INVALID = 1

    private class NativeWorkerHandle(
        script: WorkerScript,
        private val listener: WorkerListener,
        private val apiSurfaceJson: String,
        private val apiDispatcher: ((String) -> ByteArray?)?,
    ) : WorkerEngineHandle, NativeWorkerCallback {
        private val moduleResolver = script.moduleResolver
        private val lock = Any()
        private var handle: Long = 0L
        @Volatile private var released = false
        private var exitReported = false

        init {
            handle = try {
                NativeWorkerEngine.nativeCreate(
                    script.bytes,
                    script.name.toByteArray(StandardCharsets.US_ASCII),
                    script.isModule,
                    apiSurfaceJson.toByteArray(StandardCharsets.UTF_8),
                    this,
                )
            } catch (_: Throwable) {
                0L
            }
        }

        override fun start() {
            val failure = synchronized(lock) {
                if (released || handle == 0L) {
                    "native worker creation was rejected"
                } else {
                    try {
                        NativeWorkerEngine.nativeStart(handle)
                        null
                    } catch (error: Throwable) {
                        error.describe("native worker start failed")
                    }
                }
            }
            failure?.let(listener::onStartFailed)
        }

        override fun deliver(eventId: Long, event: WorkerEvent) {
            val result = synchronized(lock) {
                if (released || handle == 0L) {
                    -1
                } else {
                    try {
                        NativeWorkerEngine.nativeDeliver(
                            handle,
                            eventId,
                            event.name.toByteArray(StandardCharsets.UTF_8),
                            event.payload.toByteArray(StandardCharsets.UTF_8),
                        )
                    } catch (_: Throwable) {
                        -1
                    }
                }
            }
            when (result) {
                DELIVERY_ACCEPTED -> Unit
                DELIVERY_INVALID -> listener.onEventSettled(
                    eventId,
                    WorkerEventOutcome.PermanentFailure("native worker rejected event"),
                )
                else -> listener.onEventSettled(
                    eventId,
                    WorkerEventOutcome.RetryableFailure("native worker unavailable"),
                )
            }
        }

        override fun terminate() {
            synchronized(lock) {
                if (released) return
                released = true
                val current = handle
                handle = 0L
                if (current != 0L) {
                    runCatching { NativeWorkerEngine.nativeTerminate(current) }
                    runCatching { NativeWorkerEngine.nativeRelease(current) }
                }
            }
        }

        override fun onStarted() {
            if (isReleased()) return
            listener.onStarted()
        }

        override fun onStartFailed(reason: String) {
            if (isReleased()) return
            listener.onStartFailed(reason.take(MAX_REASON_CHARS))
        }

        override fun onEventSettled(eventId: Long, outcome: Int, reason: String) {
            if (isReleased()) return
            listener.onEventSettled(eventId, toOutcome(outcome, reason))
        }

        override fun onExited(reason: String) {
            val report = synchronized(lock) {
                if (exitReported) {
                    false
                } else {
                    exitReported = true
                    true
                }
            }
            if (report) listener.onExited(reason.take(MAX_REASON_CHARS))
        }

        override fun resolveModule(canonicalPath: String): ByteArray? {
            if (isReleased()) return null
            return try {
                val source = moduleResolver?.resolve(canonicalPath) ?: return null
                if (source.size > WorkerScript.MAX_SOURCE_BYTES) return null
                source.copyOf()
            } catch (_: Exception) {
                null
            }
        }

        override fun dispatchApi(request: String): ByteArray? {
            if (isReleased()) return null
            val dispatcher = apiDispatcher ?: return null
            return try {
                dispatcher(request)?.takeIf { it.size <= WorkerApiLimits.MAX_REPLY_BYTES }?.copyOf()
            } catch (_: Exception) {
                null
            }
        }

        private fun isReleased(): Boolean = released

        private fun toOutcome(outcome: Int, reason: String): WorkerEventOutcome = when (outcome) {
            0 -> WorkerEventOutcome.Completed
            1 -> WorkerEventOutcome.RetryableFailure(reason)
            2 -> WorkerEventOutcome.PermanentFailure(reason)
            else -> WorkerEventOutcome.RetryableFailure("unknown native outcome")
        }

        private fun Throwable.describe(fallback: String): String =
            message?.takeIf { it.isNotBlank() }?.take(MAX_REASON_CHARS) ?: fallback
    }

    private const val MAX_REASON_CHARS = 512
}
