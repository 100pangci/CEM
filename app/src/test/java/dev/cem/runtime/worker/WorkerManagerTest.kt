package dev.cem.runtime.worker

import dev.cem.contract.ProfileKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * State-machine tests. They never start an Android/Chrome/JS runtime: the
 * backend, clock and scheduler are all deterministic fakes.
 */
class WorkerManagerTest {
    private val limits = WorkerLimits(
        maxWorkers = 4,
        maxEventQueue = 8,
        maxEventNameChars = 16,
        maxEventPayloadChars = 32,
        maxEntryPointChars = 32,
        startTimeoutMillis = 300L,
        eventTimeoutMillis = 500L,
        idleTimeoutMillis = 1_000L,
        retryDelayMillis = 100L,
        stopTimeoutMillis = 200L,
        maxConsecutiveFailures = 3,
    )
    private val profile = ProfileKey("profile-1")

    private lateinit var backend: FakeWorkerBackend
    private lateinit var scheduler: ManualWorkerScheduler
    private lateinit var manager: WorkerManager

    @Before
    fun setUp() {
        backend = FakeWorkerBackend()
        scheduler = ManualWorkerScheduler()
        manager = newManager(limits)
    }

    @After
    fun tearDown() {
        manager.close()
    }

    @Test
    fun eventWakesStoppedWorkerAndSerialQueueDrainsInOrder() {
        assertTrue(manager.register(registration()) is WorkerRegistrationResult.Registered)

        val first = accepted(dispatch("one"))
        assertEquals(WorkerState.RUNNING, snapshot().state)
        assertEquals(1, backend.launches.size)
        assertEquals(listOf(first.eventId), backend.launchAt(0).instance!!.delivered.map { it.first })
        assertEquals(0, snapshot().queuedEvents)
        assertEquals(first.eventId, snapshot().inFlightEventId)

        val second = accepted(dispatch("two"))
        val third = accepted(dispatch("three"))
        assertEquals(2, snapshot().queuedEvents)
        assertEquals(1, backend.launchAt(0).instance!!.delivered.size)

        backend.settle(0, first.eventId)
        assertEquals(second.eventId, snapshot().inFlightEventId)
        assertEquals(1, snapshot().queuedEvents)
        assertEquals(
            listOf(second.eventId),
            backend.launchAt(0).instance!!.delivered.drop(1).map { it.first },
        )

        backend.settle(0, second.eventId)
        assertEquals(third.eventId, snapshot().inFlightEventId)
        backend.settle(0, third.eventId)
        assertNull(snapshot().inFlightEventId)
        assertEquals(0, snapshot().queuedEvents)
        assertEquals(WorkerState.RUNNING, snapshot().state)

        scheduler.advanceBy(limits.idleTimeoutMillis - 1L)
        assertEquals(WorkerState.RUNNING, snapshot().state)
        scheduler.advanceBy(1L)
        assertEquals(WorkerState.STOPPING, snapshot().state)
        assertEquals(WorkerStopReason.IDLE_TIMEOUT, snapshot().stopReason)
        assertTrue(backend.launchAt(0).instance!!.terminated)

        backend.exit(0, "idle")
        assertEquals(WorkerState.STOPPED, snapshot().state)

        val woke = accepted(dispatch("four"))
        assertEquals(2, backend.launches.size)
        assertEquals(woke.eventId, backend.launchAt(1).instance!!.delivered.single().first)
    }

    @Test
    fun queueBoundCountsTheInFlightEventAndRejectsOverflow() {
        manager.close()
        manager = newManager(limits.copy(maxEventQueue = 2))
        manager.register(registration())
        backend.autoStart = false

        val first = accepted(dispatch("a"))
        accepted(dispatch("b"))
        assertEquals(
            WorkerDispatchRejection.QUEUE_FULL,
            rejected(dispatch("c")).reason,
        )

        backend.started(0)
        assertEquals(first.eventId, snapshot().inFlightEventId)
        assertEquals(1, snapshot().queuedEvents)
        assertEquals(
            WorkerDispatchRejection.QUEUE_FULL,
            rejected(dispatch("c")).reason,
        )

        backend.settle(0, first.eventId)
        assertEquals(0, snapshot().queuedEvents)
        accepted(dispatch("d"))
        assertEquals(1, snapshot().queuedEvents)
    }

    @Test
    fun eventTimeoutRequeuesAndRetriesOnAFreshWorker() {
        manager.register(registration())
        val event = accepted(dispatch("timeout"))
        val firstInstance = backend.launchAt(0).instance!!

        scheduler.advanceBy(limits.eventTimeoutMillis)

        val failed = snapshot()
        assertEquals(WorkerState.FAILED, failed.state)
        assertNull(failed.inFlightEventId)
        assertEquals(1, failed.queuedEvents)
        assertEquals(1, failed.consecutiveFailures)
        assertEquals(WorkerFailureCode.EVENT_TIMEOUT, failed.lastFailure?.code)
        assertEquals(
            scheduler.currentMillis + limits.retryDelayMillis,
            failed.nextRetryAtMillis,
        )
        assertTrue(firstInstance.terminated)

        scheduler.advanceBy(limits.retryDelayMillis - 1L)
        assertEquals(1, backend.launches.size)
        scheduler.advanceBy(1L)

        assertEquals(2, backend.launches.size)
        assertEquals(WorkerState.RUNNING, snapshot().state)
        assertEquals(event.eventId, backend.launchAt(1).instance!!.delivered.single().first)

        backend.settle(1, event.eventId)
        assertNull(snapshot().inFlightEventId)
        assertEquals(0, snapshot().queuedEvents)
        assertEquals(0, snapshot().consecutiveFailures)
    }

    @Test
    fun retryableEventOutcomeRequeuesAndRetriesTheSameEvent() {
        manager.register(registration())
        val event = accepted(dispatch("retryable"))
        backend.settle(0, event.eventId, WorkerEventOutcome.RetryableFailure("transient"))

        val failed = snapshot()
        assertEquals(WorkerState.FAILED, failed.state)
        assertEquals(1, failed.consecutiveFailures)
        assertEquals(WorkerFailureCode.EVENT_RETRYABLE, failed.lastFailure?.code)
        assertNull(failed.inFlightEventId)
        assertEquals(1, failed.queuedEvents)

        scheduler.advanceBy(limits.retryDelayMillis)
        assertEquals(2, backend.launches.size)
        assertEquals(event.eventId, backend.launchAt(1).instance!!.delivered.single().first)
        backend.settle(1, event.eventId)
        assertEquals(WorkerState.RUNNING, snapshot().state)
    }

    @Test
    fun unexpectedExitRequeuesTheInFlightEventAndRetries() {
        manager.register(registration())
        val event = accepted(dispatch("crash"))
        val instance = backend.launchAt(0).instance!!

        backend.exit(0, "renderer crash")

        val failed = snapshot()
        assertEquals(WorkerState.FAILED, failed.state)
        assertEquals(WorkerFailureCode.UNEXPECTED_EXIT, failed.lastFailure?.code)
        assertEquals(1, failed.queuedEvents)
        assertNull(failed.inFlightEventId)
        assertTrue(instance.terminated)

        scheduler.advanceBy(limits.retryDelayMillis)
        assertEquals(2, backend.launches.size)
        assertEquals(event.eventId, snapshot().inFlightEventId)
    }

    @Test
    fun startTimeoutIsRetryableAndTerminatesTheAttempt() {
        backend.autoStart = false
        manager.register(registration())
        accepted(dispatch("start-timeout"))
        val instance = backend.launchAt(0).instance!!

        scheduler.advanceBy(limits.startTimeoutMillis)

        val failed = snapshot()
        assertEquals(WorkerState.FAILED, failed.state)
        assertEquals(WorkerFailureCode.START_TIMEOUT, failed.lastFailure?.code)
        assertEquals(1, failed.consecutiveFailures)
        assertNotNull(failed.nextRetryAtMillis)
        assertTrue(instance.terminated)
    }

    @Test
    fun startFailuresRetryUntilTheBurstLimitThenRequireExplicitRetry() {
        backend.autoStart = false
        manager.register(registration())
        accepted(dispatch("never-starts"))

        repeat(limits.maxConsecutiveFailures) { index ->
            assertEquals(WorkerState.STARTING, snapshot().state)
            backend.failStart(backend.launches.lastIndex, "reject-$index")
            val failed = snapshot()
            assertEquals(WorkerState.FAILED, failed.state)
            assertEquals(index + 1, failed.consecutiveFailures)
            if (index + 1 < limits.maxConsecutiveFailures) {
                assertNotNull(failed.nextRetryAtMillis)
                scheduler.advanceBy(limits.retryDelayMillis)
            }
        }

        val exhausted = snapshot()
        assertEquals(WorkerState.FAILED, exhausted.state)
        assertNull(exhausted.nextRetryAtMillis)
        val launchesAtLimit = backend.launches.size
        scheduler.advanceBy(limits.retryDelayMillis * 10L)
        assertEquals(launchesAtLimit, backend.launches.size)

        assertTrue(manager.retry(ref(), profile))
        assertEquals(launchesAtLimit + 1, backend.launches.size)
        assertEquals(WorkerState.STARTING, snapshot().state)
        assertEquals(0, snapshot().consecutiveFailures)
    }

    @Test
    fun lateCallbacksFromATimedOutAttemptCannotAffectItsReplacement() {
        manager.register(registration())
        val event = accepted(dispatch("late"))
        scheduler.advanceBy(limits.eventTimeoutMillis)
        assertEquals(WorkerState.FAILED, snapshot().state)

        val staleListener = backend.launchAt(0).listener
        staleListener.onStarted()
        staleListener.onEventSettled(event.eventId, WorkerEventOutcome.Completed)
        staleListener.onExited("late")
        assertEquals(WorkerState.FAILED, snapshot().state)
        assertEquals(1, snapshot().queuedEvents)
        assertNull(snapshot().inFlightEventId)

        scheduler.advanceBy(limits.retryDelayMillis)
        assertEquals(2, backend.launches.size)
        assertEquals(event.eventId, snapshot().inFlightEventId)

        staleListener.onEventSettled(event.eventId, WorkerEventOutcome.Completed)
        assertEquals(event.eventId, snapshot().inFlightEventId)
        assertEquals(0, snapshot().queuedEvents)

        backend.settle(1, event.eventId)
        assertNull(snapshot().inFlightEventId)
    }

    @Test
    fun cancelledRetryTimerDoesNotStartAnExtraAttempt() {
        backend.autoStart = false
        manager.register(registration())
        accepted(dispatch("retry-race"))
        backend.failStart(0, "first failure")
        assertEquals(WorkerState.FAILED, snapshot().state)

        assertTrue(manager.retry(ref(), profile))
        assertEquals(2, backend.launches.size)
        assertEquals(WorkerState.STARTING, snapshot().state)

        // The first failure's backoff timer is still queued in the scheduler.
        scheduler.advanceBy(limits.retryDelayMillis)
        assertEquals(2, backend.launches.size)
        assertEquals(WorkerState.STARTING, snapshot().state)
    }

    @Test
    fun registeringANewerGenerationUnloadsTheOldWorkerAndRejectsStaleTraffic() {
        val oldRef = workerRef(generation = 1L, installationId = "installation-old")
        manager.register(registration(oldRef))
        val oldEvent = accepted(dispatch("old", oldRef))
        val oldInstance = backend.launchAt(0).instance!!

        val newRef = workerRef(generation = 2L, installationId = "installation-new")
        assertEquals(
            WorkerRegistrationResult.Registered(replaced = true),
            manager.register(registration(newRef)),
        )
        assertTrue(oldInstance.terminated)
        assertNull(manager.snapshot(oldRef, profile))

        assertEquals(
            WorkerDispatchRejection.STALE_INSTALLATION,
            rejected(dispatch("stale", oldRef)).reason,
        )

        backend.started(0)
        backend.failStart(0)
        backend.settle(0, oldEvent.eventId)
        backend.exit(0)
        assertEquals(WorkerState.STOPPED, snapshot(newRef).state)

        val fresh = accepted(dispatch("new", newRef))
        assertEquals(2, backend.launches.size)
        assertEquals(fresh.eventId, backend.launchAt(1).instance!!.delivered.single().first)
    }

    @Test
    fun replacingAStartingWorkerCancelsItsOldTimers() {
        backend.autoStart = false
        val oldRef = workerRef(generation = 1L)
        manager.register(registration(oldRef))
        accepted(dispatch("old", oldRef))
        assertEquals(WorkerState.STARTING, snapshot(oldRef).state)

        val newRef = workerRef(generation = 2L, installationId = "installation-new")
        manager.register(registration(newRef))
        scheduler.advanceBy(limits.startTimeoutMillis + limits.retryDelayMillis)

        assertEquals(1, backend.launches.size)
        assertEquals(WorkerState.STOPPED, snapshot(newRef).state)
        backend.started(0)
        assertEquals(WorkerState.STOPPED, snapshot(newRef).state)
        assertNull(manager.snapshot(oldRef, profile))
    }

    @Test
    fun profilesHaveIndependentWorkersQueuesAndStaleGenerationChecks() {
        val p1 = ProfileKey("profile-a")
        val p2 = ProfileKey("profile-b", incognito = true)
        val p3 = ProfileKey("profile-c")
        val shared = workerRef()
        manager.register(registration(shared, p1))
        manager.register(registration(shared, p2))

        val first = accepted(dispatch("first", shared, p1))
        val second = accepted(dispatch("second", shared, p2))
        assertEquals(2, backend.launches.size)
        assertEquals(first.eventId, backend.launchAt(0).instance!!.delivered.single().first)
        assertEquals(second.eventId, backend.launchAt(1).instance!!.delivered.single().first)

        backend.settle(0, first.eventId)
        assertNull(snapshot(shared, p1).inFlightEventId)
        assertEquals(second.eventId, snapshot(shared, p2).inFlightEventId)

        assertEquals(
            WorkerDispatchRejection.PROFILE_NOT_REGISTERED,
            rejected(dispatch("third", shared, p3)).reason,
        )

        assertEquals(1, manager.unregisterProfile(p1))
        assertNull(manager.snapshot(shared, p1))
        assertEquals(WorkerState.RUNNING, snapshot(shared, p2).state)
        assertEquals(
            WorkerDispatchRejection.PROFILE_NOT_REGISTERED,
            rejected(dispatch("again", shared, p1)).reason,
        )
    }

    @Test
    fun replacingAGenerationInOneProfileDoesNotTouchAnotherProfile() {
        val p1 = ProfileKey("profile-a")
        val p2 = ProfileKey("profile-b")
        val oldRef = workerRef(generation = 1L, installationId = "installation-1")
        manager.register(registration(oldRef, p1))
        manager.register(registration(oldRef, p2))
        accepted(dispatch("p1", oldRef, p1))
        val p2Event = accepted(dispatch("p2", oldRef, p2))

        val newRef = workerRef(generation = 2L, installationId = "installation-2")
        assertEquals(
            WorkerRegistrationResult.Registered(replaced = true),
            manager.register(registration(newRef, p1)),
        )
        assertTrue(backend.launchAt(0).instance!!.terminated)
        assertEquals(WorkerState.STOPPED, snapshot(newRef, p1).state)
        assertEquals(WorkerState.RUNNING, snapshot(oldRef, p2).state)
        assertEquals(
            WorkerDispatchRejection.STALE_INSTALLATION,
            rejected(dispatch("stale", oldRef, p1)).reason,
        )
        assertEquals(
            WorkerRegistrationRejection.STALE_INSTALLATION,
            rejectedRegistration(registration(oldRef, p1)).reason,
        )
        assertEquals(p2Event.eventId, snapshot(oldRef, p2).inFlightEventId)
    }

    @Test
    fun keepAliveExtendsTheIdleDeadlineOnlyForRunningWorkers() {
        manager.register(registration())
        val event = accepted(dispatch("keepalive"))
        backend.settle(0, event.eventId)

        scheduler.advanceBy(limits.idleTimeoutMillis - 1L)
        assertTrue(manager.keepAlive(ref(), profile))
        scheduler.advanceBy(limits.idleTimeoutMillis - 1L)
        assertEquals(WorkerState.RUNNING, snapshot().state)

        scheduler.advanceBy(1L)
        assertEquals(WorkerState.STOPPING, snapshot().state)
        assertFalse(manager.keepAlive(ref(), profile))
        assertFalse(manager.keepAlive(workerRef(extensionId = "other"), profile))
    }

    @Test
    fun stopTimeoutForcesStoppedWhenTheBackendNeverReportsExit() {
        manager.register(registration())
        val event = accepted(dispatch("stop"))
        backend.settle(0, event.eventId)
        val instance = backend.launchAt(0).instance!!

        scheduler.advanceBy(limits.idleTimeoutMillis)
        assertEquals(WorkerState.STOPPING, snapshot().state)
        assertTrue(instance.terminated)

        scheduler.advanceBy(limits.stopTimeoutMillis)
        assertEquals(WorkerState.STOPPED, snapshot().state)
        assertEquals(WorkerStopReason.STOP_TIMEOUT, snapshot().stopReason)

        backend.exit(0, "late")
        assertEquals(WorkerState.STOPPED, snapshot().state)
    }

    @Test
    fun anEventArrivingWhileStoppingStartsAFreshWorkerAfterExit() {
        manager.register(registration())
        val first = accepted(dispatch("first"))
        backend.settle(0, first.eventId)
        scheduler.advanceBy(limits.idleTimeoutMillis)
        assertEquals(WorkerState.STOPPING, snapshot().state)

        val during = accepted(dispatch("during-stop"))
        assertEquals(WorkerState.STOPPING, snapshot().state)
        assertEquals(1, snapshot().queuedEvents)

        backend.exit(0, "idle stop")
        assertEquals(2, backend.launches.size)
        assertEquals(WorkerState.RUNNING, snapshot().state)
        assertEquals(during.eventId, backend.launchAt(1).instance!!.delivered.single().first)
    }

    @Test
    fun permanentEventFailureDropsTheEventAndKeepsTheWorkerRunning() {
        manager.register(registration())
        val event = accepted(dispatch("bad"))
        backend.settle(0, event.eventId, WorkerEventOutcome.PermanentFailure("invalid event"))

        val current = snapshot()
        assertEquals(WorkerState.RUNNING, current.state)
        assertNull(current.inFlightEventId)
        assertEquals(0, current.queuedEvents)
        assertEquals(WorkerFailureCode.EVENT_PERMANENT, current.lastFailure?.code)
        assertEquals(0, current.consecutiveFailures)
    }

    @Test
    fun unregisterAndCloseInvalidateLateCallbacksAndFutureTraffic() {
        manager.register(registration())
        val event = accepted(dispatch("unregister"))
        val instance = backend.launchAt(0).instance!!

        assertTrue(manager.unregister(ref(), profile))
        assertTrue(instance.terminated)
        assertNull(manager.snapshot(ref(), profile))

        backend.started(0)
        backend.settle(0, event.eventId)
        backend.exit(0)
        assertNull(manager.snapshot(ref(), profile))
        assertEquals(
            WorkerDispatchRejection.NOT_REGISTERED,
            rejected(dispatch("after")).reason,
        )

        manager.close()
        assertEquals(
            WorkerDispatchRejection.MANAGER_CLOSED,
            rejected(dispatch("closed")).reason,
        )
        assertEquals(
            WorkerRegistrationRejection.MANAGER_CLOSED,
            rejectedRegistration(registration()).reason,
        )
        assertFalse(manager.keepAlive(ref(), profile))
        assertFalse(manager.retry(ref(), profile))
    }

    @Test
    fun closeTerminatesEveryRealmAndAllowsLateCallbacks() {
        val p1 = ProfileKey("profile-a")
        val p2 = ProfileKey("profile-b")
        manager.register(registration(ref(), p1))
        manager.register(registration(ref(), p2))
        val first = accepted(dispatch("a", ref(), p1))
        val second = accepted(dispatch("b", ref(), p2))
        val instanceOne = backend.launchAt(0).instance!!
        val instanceTwo = backend.launchAt(1).instance!!

        manager.close()
        assertTrue(instanceOne.terminated)
        assertTrue(instanceTwo.terminated)
        assertNull(manager.snapshot(ref(), p1))
        assertNull(manager.snapshot(ref(), p2))

        backend.settle(0, first.eventId)
        backend.settle(1, second.eventId)
        manager.close()
        assertEquals(
            WorkerDispatchRejection.MANAGER_CLOSED,
            rejected(dispatch("closed", ref(), p1)).reason,
        )
    }

    @Test
    fun invalidEntryPointsAndEventsAreRejectedBeforeWakingTheBackend() {
        assertEquals(
            WorkerRegistrationRejection.INVALID_ENTRY_POINT,
            rejectedRegistration(registration(entryPoint = "")).reason,
        )
        assertEquals(
            WorkerRegistrationRejection.INVALID_ENTRY_POINT,
            rejectedRegistration(registration(entryPoint = " \t ")).reason,
        )
        assertEquals(
            WorkerRegistrationRejection.INVALID_ENTRY_POINT,
            rejectedRegistration(
                registration(entryPoint = "x".repeat(limits.maxEntryPointChars + 1)),
            ).reason,
        )

        manager.register(registration())
        assertEquals(WorkerDispatchRejection.INVALID_EVENT, rejected(dispatch("")).reason)
        assertEquals(
            WorkerDispatchRejection.INVALID_EVENT,
            rejected(dispatch("bad\nname")).reason,
        )
        assertEquals(
            WorkerDispatchRejection.INVALID_EVENT,
            rejected(dispatch("x".repeat(limits.maxEventNameChars + 1))).reason,
        )
        assertEquals(
            WorkerDispatchRejection.INVALID_EVENT,
            rejected(dispatch("ok", payload = "x".repeat(limits.maxEventPayloadChars + 1))).reason,
        )
        assertEquals(0, backend.launches.size)
    }

    @Test
    fun workerCapacityAndStaleRegistrationAreEnforced() {
        manager.close()
        manager = newManager(limits.copy(maxWorkers = 1))
        val first = workerRef(extensionId = "extension-a")
        val second = workerRef(extensionId = "extension-b")
        assertTrue(manager.register(registration(first)) is WorkerRegistrationResult.Registered)
        assertEquals(
            WorkerRegistrationRejection.CAPACITY_EXCEEDED,
            rejectedRegistration(registration(second)).reason,
        )

        val newer = workerRef(
            extensionId = "extension-a",
            installationId = "installation-next",
            generation = 2L,
        )
        assertEquals(
            WorkerRegistrationResult.Registered(replaced = true),
            manager.register(registration(newer)),
        )
        val older = workerRef(
            extensionId = "extension-a",
            installationId = "installation-previous",
            generation = 1L,
        )
        assertEquals(
            WorkerRegistrationRejection.STALE_INSTALLATION,
            rejectedRegistration(registration(older)).reason,
        )
    }

    @Test
    fun dispatchWhileFailedWithScheduledBackoffWaitsForTheTimer() {
        backend.autoStart = false
        manager.register(registration())
        accepted(dispatch("first"))
        backend.failStart(0, "reject")
        assertEquals(WorkerState.FAILED, snapshot().state)

        val queued = accepted(dispatch("second"))
        assertEquals(WorkerState.FAILED, snapshot().state)
        assertEquals(2, snapshot().queuedEvents)
        assertEquals(1, backend.launches.size)

        scheduler.advanceBy(limits.retryDelayMillis)
        assertEquals(2, backend.launches.size)
        assertEquals(WorkerState.STARTING, snapshot().state)
        assertEquals(2, snapshot().queuedEvents)
        assertTrue(queued.eventId > 0L)
        assertEquals(0, backend.launchAt(1).instance!!.delivered.size)
    }

    private fun newManager(source: WorkerLimits): WorkerManager =
        WorkerManager(backend, scheduler, scheduler, source)

    private fun registration(
        target: dev.cem.contract.InstallationRef = ref(),
        targetProfile: ProfileKey = profile,
        entryPoint: String = "worker.js",
    ): WorkerRegistration = WorkerRegistration(target, targetProfile, entryPoint)

    private fun ref(
        extensionId: String = "extension-test",
        installationId: String = "installation-1",
        generation: Long = 1L,
    ) = workerRef(extensionId, installationId, generation)

    private fun dispatch(
        name: String,
        target: dev.cem.contract.InstallationRef = ref(),
        targetProfile: ProfileKey = profile,
        payload: String = "",
    ): WorkerDispatchResult =
        manager.dispatch(target, targetProfile, WorkerEvent(name, payload))

    private fun snapshot(
        target: dev.cem.contract.InstallationRef = ref(),
        targetProfile: ProfileKey = profile,
    ): WorkerSnapshot = requireNotNull(manager.snapshot(target, targetProfile)) {
        "no worker registered for $targetProfile"
    }

    private fun accepted(result: WorkerDispatchResult): WorkerDispatchResult.Accepted {
        assertTrue("expected accepted but was $result", result is WorkerDispatchResult.Accepted)
        return result as WorkerDispatchResult.Accepted
    }

    private fun rejected(result: WorkerDispatchResult): WorkerDispatchResult.Rejected {
        assertTrue("expected rejected but was $result", result is WorkerDispatchResult.Rejected)
        return result as WorkerDispatchResult.Rejected
    }

    private fun rejectedRegistration(registration: WorkerRegistration): WorkerRegistrationResult.Rejected {
        val result = manager.register(registration)
        assertTrue("expected rejected but was $result", result is WorkerRegistrationResult.Rejected)
        return result as WorkerRegistrationResult.Rejected
    }
}
