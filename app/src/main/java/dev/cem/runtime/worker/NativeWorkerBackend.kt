package dev.cem.runtime.worker

/**
 * Worker backend that executes each script in an isolated native QuickJS-NG
 * engine, never Chromium, Chrome, Android or a network stack. Each engine is
 * isolated from other workers at the JS runtime/heap level; it is not a separate
 * OS process and does not protect the host process from a native QuickJS engine
 * vulnerability. This remains an experimental execution backend.
 *
 * ## Explicit capabilities
 * - classic scripts and MV3 ES modules with bounded, package-relative static
 *   imports; `self`/`globalThis`, addEventListener, onmessage,
 *   setTimeout/setInterval/clearTimeout/clearInterval, queueMicrotask and a
 *   bounded console;
 * - one event at a time; handlers may return a Promise that is awaited;
 * - no listener => permanent failure; throw/reject => retryable failure.
 *
 * ## Explicit missing features (fail closed)
 * - no `chrome.*`/`browser.*`, extension origin, popup/options, alarms,
 *   declarativeNetRequest or storage APIs;
 * - no fetch/XMLHttpRequest/WebSocket/EventSource, no dynamic `import()`,
 *   `importScripts`, require, filesystem/std/os/process, Android/JNI object
 *   exposure, crypto/IndexedDB/localStorage;
 * - no Worker nesting, SharedArrayBuffer host hooks, WebAssembly, source maps,
 *   DevTools protocol, transferable/structured-clone semantics or event ports;
 * - event payloads are opaque strings, not structured clones;
 * - an idle worker runs pending timers until the manager idle timeout, but no
 *   host keepalive is fabricated by this backend.
 *
 * Native limits are fixed by the C++ core: 16 MiB heap, 256 KiB JS stack,
 * 2 MiB entry script and static module graph, 128 modules including the entry, 512 B event
 * name, 256 KiB UTF-8 payload, 2 s startup and 8 s event budgets, 4096 jobs per
 * event, 128 timers, 64 timer callbacks per turn, 16384 idle timer
 * callbacks/microtasks per second and 64 KiB console capture.
 */
internal class NativeWorkerBackend(
    private val sources: WorkerSourceResolver,
    private val engine: WorkerEngine = NativeWorkerEngine,
) : WorkerBackend {
    override fun create(request: WorkerLaunch, listener: WorkerListener): WorkerInstance =
        Launch(request, listener)

    private inner class Launch(
        private val request: WorkerLaunch,
        private val listener: WorkerListener,
    ) : WorkerInstance {
        private var handle: WorkerEngineHandle? = null
        private var terminated = false

        override fun start() {
            if (terminated) return
            if (!engine.isAvailable) {
                listener.onStartFailed("native JS worker is unavailable")
                return
            }
            val script = try {
                sources.resolve(request)
            } catch (failure: Throwable) {
                listener.onStartFailed(failure.describe("worker source resolution failed"))
                return
            }
            if (script == null) {
                listener.onStartFailed("worker source is unavailable")
                return
            }
            if (terminated) return
            val opened = try {
                engine.open(request, script, listener)
            } catch (failure: Throwable) {
                listener.onStartFailed(failure.describe("native worker open failed"))
                return
            }
            if (terminated) {
                runCatching { opened.terminate() }
                return
            }
            handle = opened
            try {
                opened.start()
            } catch (failure: Throwable) {
                runCatching { opened.terminate() }
                listener.onStartFailed(failure.describe("native worker start failed"))
            }
        }

        override fun deliver(eventId: Long, event: WorkerEvent) {
            if (terminated) {
                listener.onEventSettled(
                    eventId,
                    WorkerEventOutcome.RetryableFailure("worker terminated"),
                )
                return
            }
            val current = handle
            if (current == null) {
                listener.onEventSettled(
                    eventId,
                    WorkerEventOutcome.RetryableFailure("worker not started"),
                )
                return
            }
            current.deliver(eventId, event)
        }

        override fun terminate() {
            if (terminated) return
            terminated = true
            handle?.let { runCatching { it.terminate() } }
        }
    }

    private fun Throwable.describe(fallback: String): String =
        message?.takeIf { it.isNotBlank() }?.take(MAX_REASON_CHARS) ?: fallback

    private companion object {
        const val MAX_REASON_CHARS = 512
    }
}
