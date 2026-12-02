package dev.cem.runtime.worker

import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.InstallationRef

/**
 * Deterministic clock/scheduler used by the worker state-machine tests.
 *
 * The manager is single-threaded by contract, so advancing time does not need
 * synchronization here. Tasks run in due-time then insertion order. A task may
 * schedule more work while it runs, including zero-delay work; the advance loop
 * picks that work up before completing.
 */
internal class ManualWorkerScheduler(initialNowMillis: Long = 0L) : WorkerClock, WorkerScheduler {
    private class Task(
        val sequence: Long,
        val dueMillis: Long,
        val action: () -> Unit,
    ) : ScheduledTask {
        var cancelled = false

        override fun cancel() {
            cancelled = true
        }
    }

    private val tasks = mutableListOf<Task>()
    private var sequence = 0L

    var currentMillis: Long = initialNowMillis
        private set

    override fun nowMillis(): Long = currentMillis

    override fun schedule(delayMillis: Long, action: () -> Unit): ScheduledTask {
        require(delayMillis >= 0L) { "delay must not be negative" }
        val task = Task(sequence++, saturatingAdd(currentMillis, delayMillis), action)
        tasks += task
        return task
    }

    fun advanceBy(deltaMillis: Long) {
        require(deltaMillis >= 0L) { "delta must not be negative" }
        val target = saturatingAdd(currentMillis, deltaMillis)
        while (true) {
            val next = tasks.asSequence()
                .filter { !it.cancelled && it.dueMillis <= target }
                .minWithOrNull(compareBy<Task>({ it.dueMillis }, { it.sequence }))
                ?: break
            tasks.remove(next)
            currentMillis = maxOf(currentMillis, next.dueMillis)
            next.action()
        }
        currentMillis = target
        val iterator = tasks.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().cancelled) iterator.remove()
        }
    }

    fun pendingTasks(): Int = tasks.count { !it.cancelled }

    private fun saturatingAdd(base: Long, delta: Long): Long =
        if (base > Long.MAX_VALUE - delta) Long.MAX_VALUE else base + delta
}

/** Test backend with explicit control over start, settle and exit callbacks. */
internal class FakeWorkerBackend : WorkerBackend {
    class Launch(
        val request: WorkerLaunch,
        val listener: WorkerListener,
    ) {
        var instance: FakeWorkerInstance? = null
    }

    class FakeWorkerInstance(
        private val owner: FakeWorkerBackend,
        val launch: Launch,
        val listener: WorkerListener,
    ) : WorkerInstance {
        val delivered = mutableListOf<Pair<Long, WorkerEvent>>()
        var started = false
        var terminated = false

        override fun start() {
            started = true
            if (owner.autoStart) listener.onStarted()
        }

        override fun deliver(eventId: Long, event: WorkerEvent) {
            delivered += eventId to event
            if (owner.autoComplete) listener.onEventSettled(eventId, WorkerEventOutcome.Completed)
        }

        override fun terminate() {
            terminated = true
            if (owner.autoExitOnTerminate) listener.onExited("terminated")
        }
    }

    val launches = mutableListOf<Launch>()

    /** Start succeeds synchronously from [WorkerInstance.start] when true. */
    var autoStart = true

    /** Every delivered event completes successfully when true. */
    var autoComplete = false

    /** Synchronously report exit from [WorkerInstance.terminate] when true. */
    var autoExitOnTerminate = false

    override fun create(request: WorkerLaunch, listener: WorkerListener): WorkerInstance {
        val launch = Launch(request, listener)
        launches += launch
        return FakeWorkerInstance(this, launch, listener).also { launch.instance = it }
    }

    fun launchAt(index: Int): Launch = launches[index]

    fun started(index: Int) = launchAt(index).listener.onStarted()

    fun failStart(index: Int, reason: String = "start failed") =
        launchAt(index).listener.onStartFailed(reason)

    fun settle(
        index: Int,
        eventId: Long,
        outcome: WorkerEventOutcome = WorkerEventOutcome.Completed,
    ) = launchAt(index).listener.onEventSettled(eventId, outcome)

    fun exit(index: Int, reason: String = "exit") =
        launchAt(index).listener.onExited(reason)
}

internal fun workerRef(
    extensionId: String = "extension-test",
    installationId: String = "installation-1",
    generation: Long = 1L,
): InstallationRef = InstallationRef(ExtensionInstallation(extensionId, installationId), generation)
