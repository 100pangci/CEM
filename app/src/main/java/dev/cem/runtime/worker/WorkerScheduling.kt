package dev.cem.runtime.worker

/**
 * Explicit monotonic time source for the worker state machine.
 *
 * The manager never reads the system clock directly. Production hosts must
 * inject a non-decreasing monotonic source; tests inject a manual clock so
 * timeout and idle behaviour is deterministic.
 */
internal fun interface WorkerClock {
    fun nowMillis(): Long
}

/**
 * Injected timer source. The manager never creates threads or real timers.
 *
 * Contract:
 * - [schedule] must not run [action] before returning.
 * - [action] runs at most once unless the returned task is cancelled first.
 * - [ScheduledTask.cancel] may race with [action]; it is best effort. The
 *   manager validates attempt/state identities inside every callback, so a
 *   late or duplicate fire cannot resurrect an old worker.
 * - Negative delays are a programming error and should be rejected.
 */
internal interface WorkerScheduler {
    fun schedule(delayMillis: Long, action: () -> Unit): ScheduledTask
}

/** Handle for one scheduled action. Cancelling an already-fired action is a no-op. */
internal fun interface ScheduledTask {
    fun cancel()
}
