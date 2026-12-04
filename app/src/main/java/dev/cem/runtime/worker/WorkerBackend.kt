package dev.cem.runtime.worker

import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey

/**
 * Injected execution backend for one worker attempt.
 *
 * There is deliberately no default implementation: this module has no
 * JavaScript engine, WebView, Chrome service-worker host or Android hook.
 *
 * Threading contract:
 * - [create] is called while the manager monitor is held. It must return a
 *   handle without invoking [WorkerListener] synchronously.
 * - [WorkerInstance.start], [WorkerInstance.deliver] and
 *   [WorkerInstance.terminate] may invoke listener callbacks synchronously on
 *   the calling thread. All listener methods are safe to call from any thread.
 * - The backend must not block `create`/`start`/`deliver`/`terminate` waiting
 *   for a listener callback that needs another thread, because callbacks are
 *   serialized on the manager monitor.
 * - [WorkerInstance.terminate] must be idempotent and may be called for a
 *   worker that already exited.
 */
internal interface WorkerBackend : AutoCloseable {
    fun create(request: WorkerLaunch, listener: WorkerListener): WorkerInstance

    override fun close() = Unit
}

/** Immutable identity and entry point for one worker launch. Never wire-supplied. */
internal data class WorkerLaunch(
    val installation: InstallationRef,
    val profile: ProfileKey,
    val entryPoint: String,
) {
    override fun toString(): String =
        "WorkerLaunch(generation=${installation.generation}, profile=<opaque>, entryPoint=<opaque>)"
}

/** A backend-owned worker attempt. One instance belongs to one launch attempt. */
internal interface WorkerInstance {
    fun start()
    fun deliver(eventId: Long, event: WorkerEvent)
    fun terminate()
}

/**
 * Per-attempt callbacks. Late callbacks from an attempt that has already been
 * stopped, timed out, replaced or unregistered are ignored by the manager.
 */
internal interface WorkerListener {
    fun onStarted()
    fun onStartFailed(reason: String)
    fun onEventSettled(eventId: Long, outcome: WorkerEventOutcome)
    fun onExited(reason: String)
}

/** Result of one dispatched event as reported by the backend. */
internal sealed interface WorkerEventOutcome {
    /** The event was processed; the worker may accept the next event. */
    data object Completed : WorkerEventOutcome

    /** The event may be retried on a fresh worker after the retry delay. */
    data class RetryableFailure(val reason: String) : WorkerEventOutcome

    /** The event is invalid and must not be retried. */
    data class PermanentFailure(val reason: String) : WorkerEventOutcome
}
