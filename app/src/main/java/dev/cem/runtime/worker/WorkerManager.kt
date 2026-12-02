package dev.cem.runtime.worker

import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey

/** Observable lifecycle of one worker realm. */
internal enum class WorkerState {
    /** No worker instance exists. The next accepted event may wake one. */
    STOPPED,

    /** A backend attempt exists and has not reported a successful start yet. */
    STARTING,

    /** The backend attempt reported start and may receive queued events. */
    RUNNING,

    /** Termination was requested and the backend has not reported exit yet. */
    STOPPING,

    /** The last attempt failed. Queued events wait for a retry or a new wake-up. */
    FAILED,
}

/** Why a worker was stopped. Retained in snapshots after the STOPPED transition. */
internal enum class WorkerStopReason {
    IDLE_TIMEOUT,
    UNREGISTERED,
    REPLACED,
    MANAGER_CLOSED,
    STOP_TIMEOUT,
    BACKEND_TERMINATION_ERROR,
}

/** Machine-readable cause of a worker failure. */
internal enum class WorkerFailureCode {
    START_REJECTED,
    START_TIMEOUT,
    START_EXCEPTION,
    EVENT_TIMEOUT,
    EVENT_RETRYABLE,
    EVENT_PERMANENT,
    DELIVERY_EXCEPTION,
    UNEXPECTED_EXIT,
}

internal data class WorkerFailure(
    val code: WorkerFailureCode,
    val detail: String = "",
)

/**
 * Hard bounds and timeouts for [WorkerManager].
 *
 * `maxEventQueue` counts outstanding events, including the one currently in
 * flight, so a worker can never hold more than this many events.
 */
internal data class WorkerLimits(
    val maxWorkers: Int = 32,
    val maxEventQueue: Int = 64,
    val maxEventNameChars: Int = 128,
    val maxEventPayloadChars: Int = 65_536,
    val maxEntryPointChars: Int = 1_024,
    val startTimeoutMillis: Long = 5_000,
    val eventTimeoutMillis: Long = 10_000,
    val idleTimeoutMillis: Long = 30_000,
    val retryDelayMillis: Long = 1_000,
    val stopTimeoutMillis: Long = 2_000,
    val maxConsecutiveFailures: Int = 4,
) {
    init {
        require(maxWorkers > 0) { "maxWorkers must be positive" }
        require(maxEventQueue > 0) { "maxEventQueue must be positive" }
        require(maxEventNameChars > 0) { "maxEventNameChars must be positive" }
        require(maxEventPayloadChars >= 0) { "maxEventPayloadChars must not be negative" }
        require(maxEntryPointChars > 0) { "maxEntryPointChars must be positive" }
        require(startTimeoutMillis > 0L) { "startTimeoutMillis must be positive" }
        require(eventTimeoutMillis > 0L) { "eventTimeoutMillis must be positive" }
        require(idleTimeoutMillis > 0L) { "idleTimeoutMillis must be positive" }
        require(retryDelayMillis > 0L) { "retryDelayMillis must be positive" }
        require(stopTimeoutMillis > 0L) { "stopTimeoutMillis must be positive" }
        require(maxConsecutiveFailures > 0) { "maxConsecutiveFailures must be positive" }
    }
}

internal sealed interface WorkerRegistrationResult {
    data class Registered(val replaced: Boolean) : WorkerRegistrationResult
    data class Rejected(val reason: WorkerRegistrationRejection) : WorkerRegistrationResult
}

internal enum class WorkerRegistrationRejection {
    MANAGER_CLOSED,
    INVALID_ENTRY_POINT,
    STALE_INSTALLATION,
    CAPACITY_EXCEEDED,
}

internal sealed interface WorkerDispatchResult {
    data class Accepted(val eventId: Long) : WorkerDispatchResult
    data class Rejected(val reason: WorkerDispatchRejection) : WorkerDispatchResult
}

internal enum class WorkerDispatchRejection {
    MANAGER_CLOSED,
    NOT_REGISTERED,

    /** A different installation reference is current for this extension/profile. */
    STALE_INSTALLATION,

    /** This installation reference is registered only in another profile. */
    PROFILE_NOT_REGISTERED,
    QUEUE_FULL,
    INVALID_EVENT,
}

/** Immutable observability snapshot. Event payloads are never exposed here. */
internal data class WorkerSnapshot(
    val state: WorkerState,
    val queuedEvents: Int,
    val inFlightEventId: Long?,
    val consecutiveFailures: Int,
    val lastFailure: WorkerFailure?,
    val nextRetryAtMillis: Long?,
    val lastActivityAtMillis: Long?,
    val stopReason: WorkerStopReason?,
)

/**
 * Host-independent MV3-style extension worker lifecycle state machine.
 *
 * ## Owned behaviour (first slice)
 * - In-memory registration keyed strictly by `(InstallationRef, ProfileKey)`.
 * - Registering a new reference for the same extension/profile atomically
 *   unloads the old worker, terminates its instance and drops its queue.
 * - Bounded per-worker event queues; overflow is rejected instead of silently
 *   dropping older events.
 * - Event-driven wake-up from `STOPPED`/`FAILED`, serial event delivery.
 * - Explicit `STOPPED` / `STARTING` / `RUNNING` / `STOPPING` / `FAILED`
 *   transitions.
 * - Start/event timeouts, retryable failures with delayed retry, an explicit
 *   retry entry point, and idle termination with keepalive.
 * - Per-attempt identity checks so late or duplicate backend callbacks from a
 *   cancelled, replaced, timed-out or unregistered worker are ignored.
 * - Stale installation generations and other profiles are rejected, never
 *   cross-delivered.
 *
 * ## Explicit integration gaps
 * This first slice is intentionally in-memory and is **not** an extension
 * registry. It does not read `InstallationStore`, the manifest, the Permission
 * Manager or the Capability Registry, and it does not persist or recover
 * registrations across process restarts. It does not check enablement,
 * installation legitimacy, grants, activeTab, incognito policy, user consent or
 * host capability. Callers must only register an `InstallationRef` that the
 * authoritative manager currently considers live, enabled and permitted; this
 * class cannot supply that authority. No JavaScript/WebView/Chrome backend is
 * provided and no real-device or Chrome-version evidence is claimed.
 *
 * ## Concurrency
 * Every public method and backend callback is serialized on one monitor.
 * [WorkerBackend.create] is called on that monitor and must return before
 * invoking callbacks. The manager creates no threads and reads no wall clock.
 */
internal class WorkerManager(
    private val backend: WorkerBackend,
    private val clock: WorkerClock,
    private val scheduler: WorkerScheduler,
    private val limits: WorkerLimits = WorkerLimits(),
) : AutoCloseable {
    private val entries = LinkedHashMap<WorkerKey, Entry>()
    private val latestByExtensionProfile = HashMap<LatestKey, InstallationRef>()
    private var nextEventId = 1L
    private var closed = false

    /**
     * Registers or replaces an in-memory worker declaration.
     *
     * A different `InstallationRef` or entry point for the same
     * extension/profile unloads the previous worker and discards its queue.
     * Older generations of the same installation are rejected. Exact
     * re-registration is idempotent.
     */
    @Synchronized
    fun register(registration: WorkerRegistration): WorkerRegistrationResult {
        if (closed) return WorkerRegistrationResult.Rejected(WorkerRegistrationRejection.MANAGER_CLOSED)
        if (!validEntryPoint(registration.entryPoint)) {
            return WorkerRegistrationResult.Rejected(WorkerRegistrationRejection.INVALID_ENTRY_POINT)
        }

        val key = registration.key
        val family = LatestKey(key.installation.installation.extensionId, key.profile)
        val known = latestByExtensionProfile[family]
        // Generation is monotonic for the current installation lineage. A lower
        // generation may not replace a newer one even if installationId rotated.
        // Uninstall followed by a fresh install is expected to unregister first;
        // otherwise this fails closed rather than reviving stale authority.
        if (known != null && key.installation.generation < known.generation) {
            return WorkerRegistrationResult.Rejected(WorkerRegistrationRejection.STALE_INSTALLATION)
        }

        val exact = entries[key]
        if (exact != null && exact.registration.entryPoint == registration.entryPoint) {
            latestByExtensionProfile[family] = key.installation
            return WorkerRegistrationResult.Registered(replaced = false)
        }

        val familyEntries = entries.values.filter {
            it.key.installation.installation.extensionId == key.installation.installation.extensionId &&
                it.key.profile == key.profile
        }
        if (entries.size - familyEntries.size >= limits.maxWorkers) {
            return WorkerRegistrationResult.Rejected(WorkerRegistrationRejection.CAPACITY_EXCEEDED)
        }

        for (old in familyEntries) {
            entries.remove(old.key)
            discard(old, WorkerStopReason.REPLACED)
        }
        entries[key] = Entry(key, registration)
        latestByExtensionProfile[family] = key.installation
        return WorkerRegistrationResult.Registered(replaced = familyEntries.isNotEmpty())
    }

    /** Unregisters exactly this installation reference in this profile. */
    @Synchronized
    fun unregister(installation: InstallationRef, profile: ProfileKey): Boolean {
        val entry = entries.remove(WorkerKey(installation, profile)) ?: return false
        discard(entry, WorkerStopReason.UNREGISTERED)
        val family = LatestKey(installation.installation.extensionId, profile)
        if (latestByExtensionProfile[family] == installation) {
            latestByExtensionProfile.remove(family)
        }
        return true
    }

    /** Closing a browser profile unloads every worker realm in that profile. */
    @Synchronized
    fun unregisterProfile(profile: ProfileKey): Int {
        val keys = entries.keys.filter { it.profile == profile }
        for (key in keys) {
            entries.remove(key)?.let { discard(it, WorkerStopReason.UNREGISTERED) }
        }
        latestByExtensionProfile.keys.filter { it.profile == profile }.forEach {
            latestByExtensionProfile.remove(it)
        }
        return keys.size
    }

    /**
     * Dispatches an event to an exact registered worker realm.
     *
     * The call is the wake-up mechanism: a stopped worker starts, a running
     * worker receives the event when its current in-flight event settles, and a
     * failed worker without a pending retry gets a fresh external attempt.
     * Events for a stale generation or another profile never cross over.
     */
    @Synchronized
    fun dispatch(
        installation: InstallationRef,
        profile: ProfileKey,
        event: WorkerEvent,
    ): WorkerDispatchResult {
        if (closed) return WorkerDispatchResult.Rejected(WorkerDispatchRejection.MANAGER_CLOSED)
        if (!validEvent(event)) return WorkerDispatchResult.Rejected(WorkerDispatchRejection.INVALID_EVENT)

        val key = WorkerKey(installation, profile)
        val entry = entries[key]
            ?: return WorkerDispatchResult.Rejected(classifyMissing(key))
        if (outstandingEvents(entry) >= limits.maxEventQueue) {
            return WorkerDispatchResult.Rejected(WorkerDispatchRejection.QUEUE_FULL)
        }

        val pending = Pending(allocateEventId(), event)
        entry.queue.addLast(pending)
        entry.lastActivityAtMillis = clock.nowMillis()
        cancelIdle(entry.attempt)

        when (entry.state) {
            WorkerState.STOPPED -> startAttempt(entry)
            WorkerState.RUNNING -> pump(entry)
            WorkerState.FAILED -> {
                // A pending backoff timer owns the next attempt. Without one the
                // previous burst exhausted its retries; this new external event
                // deliberately grants a fresh burst.
                if (entry.retryTimer == null) {
                    entry.consecutiveFailures = 0
                    startAttempt(entry)
                }
            }
            WorkerState.STARTING, WorkerState.STOPPING -> Unit
        }
        return WorkerDispatchResult.Accepted(pending.id)
    }

    /**
     * Extends a running worker's idle deadline. Returns `false` when no worker
     * is registered or it is not running.
     *
     * This only resets this state machine's idle timer; it does not define or
     * impersonate a backend keepalive/extension-API message.
     */
    @Synchronized
    fun keepAlive(installation: InstallationRef, profile: ProfileKey): Boolean {
        if (closed) return false
        val entry = entries[WorkerKey(installation, profile)] ?: return false
        if (entry.state != WorkerState.RUNNING) return false
        entry.lastActivityAtMillis = clock.nowMillis()
        if (entry.inFlight == null && entry.queue.isEmpty()) {
            entry.attempt?.let { scheduleIdle(entry, it) }
        }
        return true
    }

    /**
     * Grants a fresh retry burst after a failed worker reached its automatic
     * retry limit. Returns `false` when there is nothing failed or queued.
     */
    @Synchronized
    fun retry(installation: InstallationRef, profile: ProfileKey): Boolean {
        if (closed) return false
        val entry = entries[WorkerKey(installation, profile)] ?: return false
        if (entry.state != WorkerState.FAILED || entry.queue.isEmpty()) return false
        entry.consecutiveFailures = 0
        cancelRetry(entry)
        startAttempt(entry)
        return true
    }

    @Synchronized
    fun snapshot(installation: InstallationRef, profile: ProfileKey): WorkerSnapshot? {
        val entry = entries[WorkerKey(installation, profile)] ?: return null
        return WorkerSnapshot(
            state = entry.state,
            queuedEvents = entry.queue.size,
            inFlightEventId = entry.inFlight?.id,
            consecutiveFailures = entry.consecutiveFailures,
            lastFailure = entry.lastFailure,
            nextRetryAtMillis = entry.nextRetryAtMillis,
            lastActivityAtMillis = entry.lastActivityAtMillis,
            stopReason = entry.stopReason,
        )
    }

    /** Terminates every worker and makes all later callbacks/results invalid. */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        entries.values.toList().forEach { discard(it, WorkerStopReason.MANAGER_CLOSED) }
        entries.clear()
        latestByExtensionProfile.clear()
    }

    private fun startAttempt(entry: Entry) {
        if (entry.state == WorkerState.STARTING ||
            entry.state == WorkerState.RUNNING ||
            entry.state == WorkerState.STOPPING
        ) {
            return
        }
        cancelRetry(entry)
        entry.nextRetryAtMillis = null
        if (entry.queue.isEmpty()) {
            entry.state = WorkerState.STOPPED
            return
        }

        entry.state = WorkerState.STARTING
        entry.stopReason = null
        entry.inFlight = null
        val attempt = Attempt()
        entry.attempt = attempt
        val listener = AttemptListener(entry, attempt)
        val request = WorkerLaunch(entry.key.installation, entry.key.profile, entry.registration.entryPoint)
        val instance = try {
            backend.create(request, listener)
        } catch (failure: Throwable) {
            failForRetry(
                entry,
                attempt,
                WorkerFailure(WorkerFailureCode.START_EXCEPTION, failure.describe("backend create failed")),
            )
            return
        }
        if (!isCurrent(entry, attempt)) {
            runCatching { instance.terminate() }
            return
        }
        attempt.instance = instance
        attempt.startTimer = scheduler.schedule(limits.startTimeoutMillis) {
            onStartTimeout(entry, attempt)
        }
        try {
            instance.start()
        } catch (failure: Throwable) {
            failForRetry(
                entry,
                attempt,
                WorkerFailure(WorkerFailureCode.START_EXCEPTION, failure.describe("backend start failed")),
            )
        }
    }

    @Synchronized
    private fun pump(entry: Entry) {
        if (entry.state != WorkerState.RUNNING) return
        val attempt = entry.attempt ?: return
        if (!attempt.active || entry.attempt !== attempt) return
        val instance = attempt.instance ?: return
        if (entry.inFlight != null) return

        val pending = if (entry.queue.isEmpty()) null else entry.queue.removeFirst()
        if (pending == null) {
            scheduleIdle(entry, attempt)
            return
        }

        cancelIdle(attempt)
        entry.inFlight = pending
        entry.lastActivityAtMillis = clock.nowMillis()
        attempt.eventTimer = scheduler.schedule(limits.eventTimeoutMillis) {
            onEventTimeout(entry, attempt, pending.id)
        }
        try {
            instance.deliver(pending.id, pending.event)
        } catch (failure: Throwable) {
            // A synchronous settle may already have advanced to another event.
            if (entry.inFlight?.id == pending.id) {
                failForRetry(
                    entry,
                    attempt,
                    WorkerFailure(WorkerFailureCode.DELIVERY_EXCEPTION, failure.describe("backend delivery failed")),
                )
            }
        }
    }

    private fun scheduleIdle(entry: Entry, attempt: Attempt) {
        if (entry.state != WorkerState.RUNNING || entry.inFlight != null || entry.queue.isNotEmpty()) return
        if (!isCurrent(entry, attempt)) return
        cancelIdle(attempt)
        val token = Any()
        attempt.idleToken = token
        attempt.idleTimer = scheduler.schedule(limits.idleTimeoutMillis) {
            onIdleTimeout(entry, attempt, token)
        }
    }

    @Synchronized
    private fun beginStop(entry: Entry, attempt: Attempt, reason: WorkerStopReason) {
        if (!isCurrent(entry, attempt) || entry.state != WorkerState.RUNNING) return
        entry.state = WorkerState.STOPPING
        entry.stopReason = reason
        entry.inFlight?.let {
            entry.inFlight = null
            entry.queue.addFirst(it)
        }
        cancelIdle(attempt)
        attempt.eventTimer?.cancel()
        attempt.eventTimer = null

        val instance = attempt.instance
        if (instance == null) {
            finishStopped(entry, attempt)
            return
        }
        val token = Any()
        attempt.stopToken = token
        attempt.stopTimer = scheduler.schedule(limits.stopTimeoutMillis) {
            onStopTimeout(entry, attempt, token)
        }
        try {
            instance.terminate()
        } catch (_: Throwable) {
            if (entry.attempt === attempt) {
                entry.stopReason = WorkerStopReason.BACKEND_TERMINATION_ERROR
                finishStopped(entry, attempt)
            }
        }
    }

    @Synchronized
    private fun finishStopped(entry: Entry, attempt: Attempt, terminateAgain: Boolean = false) {
        if (entry.attempt !== attempt) return
        val instance = attempt.instance
        detachAttempt(entry, attempt)
        if (terminateAgain) {
            // The stop timeout means the backend never reported exit, so make
            // one more idempotent best-effort attempt from the timer thread.
            instance?.let { runCatching { it.terminate() } }
        }
        entry.state = WorkerState.STOPPED
        entry.lastActivityAtMillis = clock.nowMillis()
        entry.consecutiveFailures = 0
        entry.nextRetryAtMillis = null
        cancelRetry(entry)
        if (entry.queue.isNotEmpty() || entry.inFlight != null) {
            startAttempt(entry)
        }
    }

    @Synchronized
    private fun failForRetry(entry: Entry, attempt: Attempt, failure: WorkerFailure) {
        if (!isCurrent(entry, attempt)) return
        val retryEvent = entry.inFlight
        detachAttempt(entry, attempt)
        if (retryEvent != null) {
            entry.inFlight = null
            entry.queue.addFirst(retryEvent)
        }
        entry.state = WorkerState.FAILED
        entry.stopReason = null
        entry.consecutiveFailures = increment(entry.consecutiveFailures)
        entry.lastFailure = failure
        entry.lastActivityAtMillis = clock.nowMillis()
        attempt.instance?.let { instance ->
            attempt.instance = null
            runCatching { instance.terminate() }
        }
        scheduleRetryOrSettle(entry)
    }

    private fun scheduleRetryOrSettle(entry: Entry) {
        if (entry.queue.isEmpty() && entry.inFlight == null) {
            entry.state = WorkerState.STOPPED
            entry.consecutiveFailures = 0
            entry.nextRetryAtMillis = null
            cancelRetry(entry)
            return
        }
        if (entry.consecutiveFailures >= limits.maxConsecutiveFailures) {
            entry.state = WorkerState.FAILED
            entry.nextRetryAtMillis = null
            cancelRetry(entry)
            return
        }

        entry.state = WorkerState.FAILED
        cancelRetry(entry)
        val token = Any()
        entry.retryToken = token
        entry.nextRetryAtMillis = deadlineFromNow(limits.retryDelayMillis)
        entry.retryTimer = scheduler.schedule(limits.retryDelayMillis) {
            onRetryTimeout(entry, token)
        }
    }

    @Synchronized
    private fun onStarted(entry: Entry, attempt: Attempt) {
        if (!isCurrent(entry, attempt) || entry.state != WorkerState.STARTING) return
        // create() is required not to call back early; a premature callback
        // cannot safely receive events before the instance handle is stored.
        if (attempt.instance == null) return
        attempt.startTimer?.cancel()
        attempt.startTimer = null
        entry.state = WorkerState.RUNNING
        entry.stopReason = null
        entry.consecutiveFailures = 0
        entry.lastFailure = null
        entry.lastActivityAtMillis = clock.nowMillis()
        pump(entry)
    }

    @Synchronized
    private fun onStartFailed(entry: Entry, attempt: Attempt, reason: String) {
        if (!isCurrent(entry, attempt) || entry.state != WorkerState.STARTING) return
        failForRetry(
            entry,
            attempt,
            WorkerFailure(WorkerFailureCode.START_REJECTED, reason.ifBlank { "backend rejected start" }),
        )
    }

    @Synchronized
    private fun onStartTimeout(entry: Entry, attempt: Attempt) {
        if (!isCurrent(entry, attempt) || entry.state != WorkerState.STARTING) return
        failForRetry(
            entry,
            attempt,
            WorkerFailure(WorkerFailureCode.START_TIMEOUT, "worker did not start in time"),
        )
    }

    @Synchronized
    private fun onEventTimeout(entry: Entry, attempt: Attempt, eventId: Long) {
        if (!isCurrent(entry, attempt) || entry.state != WorkerState.RUNNING) return
        if (entry.inFlight?.id != eventId) return
        failForRetry(
            entry,
            attempt,
            WorkerFailure(WorkerFailureCode.EVENT_TIMEOUT, "event timed out"),
        )
    }

    @Synchronized
    private fun onEventSettled(
        entry: Entry,
        attempt: Attempt,
        eventId: Long,
        outcome: WorkerEventOutcome,
    ) {
        if (!isCurrent(entry, attempt) || entry.state != WorkerState.RUNNING) return
        val inFlight = entry.inFlight ?: return
        if (inFlight.id != eventId) return
        attempt.eventTimer?.cancel()
        attempt.eventTimer = null

        when (outcome) {
            WorkerEventOutcome.Completed -> {
                entry.inFlight = null
                entry.lastActivityAtMillis = clock.nowMillis()
                entry.consecutiveFailures = 0
                pump(entry)
            }
            is WorkerEventOutcome.RetryableFailure -> failForRetry(
                entry,
                attempt,
                WorkerFailure(
                    WorkerFailureCode.EVENT_RETRYABLE,
                    outcome.reason.ifBlank { "event failed" },
                ),
            )
            is WorkerEventOutcome.PermanentFailure -> {
                entry.inFlight = null
                entry.lastActivityAtMillis = clock.nowMillis()
                entry.lastFailure = WorkerFailure(
                    WorkerFailureCode.EVENT_PERMANENT,
                    outcome.reason.ifBlank { "event rejected" },
                )
                pump(entry)
            }
        }
    }

    @Synchronized
    private fun onExited(entry: Entry, attempt: Attempt, reason: String) {
        if (!isCurrent(entry, attempt)) return
        when (entry.state) {
            WorkerState.STOPPING -> finishStopped(entry, attempt)
            WorkerState.STARTING, WorkerState.RUNNING -> failForRetry(
                entry,
                attempt,
                WorkerFailure(
                    WorkerFailureCode.UNEXPECTED_EXIT,
                    reason.ifBlank { "backend exited unexpectedly" },
                ),
            )
            WorkerState.FAILED -> detachAttempt(entry, attempt)
            WorkerState.STOPPED -> detachAttempt(entry, attempt)
        }
    }

    @Synchronized
    private fun onIdleTimeout(entry: Entry, attempt: Attempt, token: Any) {
        if (!isCurrent(entry, attempt)) return
        if (attempt.idleToken !== token) return
        attempt.idleToken = null
        attempt.idleTimer = null
        if (entry.state != WorkerState.RUNNING || entry.inFlight != null || entry.queue.isNotEmpty()) return
        beginStop(entry, attempt, WorkerStopReason.IDLE_TIMEOUT)
    }

    @Synchronized
    private fun onStopTimeout(entry: Entry, attempt: Attempt, token: Any) {
        if (entry.attempt !== attempt) return
        if (attempt.stopToken !== token || entry.state != WorkerState.STOPPING) return
        entry.stopReason = WorkerStopReason.STOP_TIMEOUT
        finishStopped(entry, attempt, terminateAgain = true)
    }

    @Synchronized
    private fun onRetryTimeout(entry: Entry, token: Any) {
        if (closed || entries[entry.key] !== entry) return
        if (entry.retryToken !== token || entry.state != WorkerState.FAILED) return
        entry.retryToken = null
        entry.retryTimer = null
        entry.nextRetryAtMillis = null
        if (entry.queue.isEmpty()) {
            entry.state = WorkerState.STOPPED
            entry.consecutiveFailures = 0
            return
        }
        startAttempt(entry)
    }

    @Synchronized
    private fun discard(entry: Entry, reason: WorkerStopReason) {
        entry.state = WorkerState.STOPPING
        entry.stopReason = reason
        entry.queue.clear()
        entry.inFlight = null
        entry.nextRetryAtMillis = null
        cancelRetry(entry)
        val attempt = entry.attempt
        if (attempt != null) {
            detachAttempt(entry, attempt)
            attempt.instance?.let { instance ->
                attempt.instance = null
                runCatching { instance.terminate() }
            }
        }
        entry.state = WorkerState.STOPPED
    }

    private fun detachAttempt(entry: Entry, attempt: Attempt) {
        if (entry.attempt === attempt) entry.attempt = null
        attempt.active = false
        attempt.startTimer?.cancel()
        attempt.startTimer = null
        attempt.eventTimer?.cancel()
        attempt.eventTimer = null
        cancelIdle(attempt)
        attempt.stopTimer?.cancel()
        attempt.stopTimer = null
        attempt.stopToken = null
    }

    private fun cancelIdle(attempt: Attempt?) {
        attempt ?: return
        attempt.idleToken = null
        attempt.idleTimer?.cancel()
        attempt.idleTimer = null
    }

    private fun cancelRetry(entry: Entry) {
        entry.retryToken = null
        entry.retryTimer?.cancel()
        entry.retryTimer = null
    }

    private fun isCurrent(entry: Entry, attempt: Attempt): Boolean =
        !closed && entries[entry.key] === entry && entry.attempt === attempt && attempt.active

    private fun classifyMissing(key: WorkerKey): WorkerDispatchRejection {
        val known = latestByExtensionProfile[
            LatestKey(key.installation.installation.extensionId, key.profile)
        ]
        if (known != null && key.installation.generation < known.generation) {
            return WorkerDispatchRejection.STALE_INSTALLATION
        }
        val profileHasEntries = entries.keys.any { it.profile == key.profile }
        val referenceLivesInAnotherProfile =
            entries.keys.any { it.installation == key.installation && it.profile != key.profile }
        return if (!profileHasEntries && referenceLivesInAnotherProfile) {
            WorkerDispatchRejection.PROFILE_NOT_REGISTERED
        } else {
            WorkerDispatchRejection.NOT_REGISTERED
        }
    }

    private fun outstandingEvents(entry: Entry): Int =
        entry.queue.size + if (entry.inFlight != null) 1 else 0

    private fun validEntryPoint(value: String): Boolean =
        value.isNotEmpty() &&
            value.length <= limits.maxEntryPointChars &&
            value.any { !it.isWhitespace() } &&
            value.none { it.isISOControl() }

    private fun validEvent(event: WorkerEvent): Boolean =
        event.name.isNotEmpty() &&
            event.name.length <= limits.maxEventNameChars &&
            event.name.none { it.isISOControl() } &&
            event.payload.length <= limits.maxEventPayloadChars

    private fun allocateEventId(): Long {
        val id = nextEventId
        nextEventId = if (nextEventId == Long.MAX_VALUE) 1L else nextEventId + 1L
        return id
    }

    private fun deadlineFromNow(delayMillis: Long): Long {
        val now = clock.nowMillis()
        return if (now > Long.MAX_VALUE - delayMillis) Long.MAX_VALUE else now + delayMillis
    }

    private fun increment(value: Int): Int =
        if (value == Int.MAX_VALUE) Int.MAX_VALUE else value + 1

    private fun Throwable.describe(fallback: String): String =
        message?.takeIf { it.isNotBlank() } ?: fallback

    private inner class AttemptListener(
        private val entry: Entry,
        private val attempt: Attempt,
    ) : WorkerListener {
        override fun onStarted() = this@WorkerManager.onStarted(entry, attempt)

        override fun onStartFailed(reason: String) =
            this@WorkerManager.onStartFailed(entry, attempt, reason)

        override fun onEventSettled(eventId: Long, outcome: WorkerEventOutcome) =
            this@WorkerManager.onEventSettled(entry, attempt, eventId, outcome)

        override fun onExited(reason: String) =
            this@WorkerManager.onExited(entry, attempt, reason)
    }

    private class Entry(
        val key: WorkerKey,
        val registration: WorkerRegistration,
    ) {
        var state: WorkerState = WorkerState.STOPPED
        var attempt: Attempt? = null
        val queue = ArrayDeque<Pending>()
        var inFlight: Pending? = null
        var consecutiveFailures: Int = 0
        var lastFailure: WorkerFailure? = null
        var nextRetryAtMillis: Long? = null
        var lastActivityAtMillis: Long? = null
        var stopReason: WorkerStopReason? = null
        var retryTimer: ScheduledTask? = null
        var retryToken: Any? = null
    }

    private class Attempt {
        var active: Boolean = true
        var instance: WorkerInstance? = null
        var startTimer: ScheduledTask? = null
        var eventTimer: ScheduledTask? = null
        var idleTimer: ScheduledTask? = null
        var idleToken: Any? = null
        var stopTimer: ScheduledTask? = null
        var stopToken: Any? = null
    }

    private data class Pending(val id: Long, val event: WorkerEvent)

    private data class LatestKey(
        val extensionId: String,
        val profile: ProfileKey,
    )
}
