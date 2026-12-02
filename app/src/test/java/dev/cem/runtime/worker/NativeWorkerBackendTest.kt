package dev.cem.runtime.worker

import dev.cem.contract.ProfileKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Backend integration tests with an injected engine. They never load the
 * native library, start a JS runtime or touch Android.
 */
class NativeWorkerBackendTest {
    private val profile = ProfileKey("profile-1")
    private val request = WorkerLaunch(workerRef(), profile, "worker.js")

    private class RecordingListener : WorkerListener {
        var started = 0
        val startFailures = mutableListOf<String>()
        val settled = mutableListOf<Triple<Long, WorkerEventOutcome, String?>>()
        val exits = mutableListOf<String>()

        override fun onStarted() {
            started += 1
        }

        override fun onStartFailed(reason: String) {
            startFailures += reason
        }

        override fun onEventSettled(eventId: Long, outcome: WorkerEventOutcome) {
            settled += Triple(eventId, outcome, (outcome as? WorkerEventOutcome.RetryableFailure)?.reason)
        }

        override fun onExited(reason: String) {
            exits += reason
        }
    }

    private class FakeHandle(
        val listener: WorkerListener,
        private val startFailure: Throwable? = null,
    ) : WorkerEngineHandle {
        var started = 0
        var terminated = 0
        val delivered = mutableListOf<Pair<Long, WorkerEvent>>()

        override fun start() {
            started += 1
            if (startFailure != null) throw startFailure
        }

        override fun deliver(eventId: Long, event: WorkerEvent) {
            delivered += eventId to event
        }

        override fun terminate() {
            terminated += 1
        }

        fun reportStarted() = listener.onStarted()
    }

    private class FakeEngine(
        override var isAvailable: Boolean = true,
    ) : WorkerEngine {
        var opens = 0
        var lastScript: WorkerScript? = null
        var lastRequest: WorkerLaunch? = null
        var openFailure: Throwable? = null
        var startFailure: Throwable? = null
        var handle: FakeHandle? = null

        override fun open(
            request: WorkerLaunch,
            script: WorkerScript,
            listener: WorkerListener,
        ): WorkerEngineHandle {
            openFailure?.let { throw it }
            opens += 1
            lastRequest = request
            lastScript = script
            return FakeHandle(listener, startFailure).also { handle = it }
        }
    }

    private fun backend(
        engine: FakeEngine,
        resolver: WorkerSourceResolver,
    ) = NativeWorkerBackend(resolver, engine)

    private fun script() = WorkerScript("self.addEventListener('x', function () {});".toByteArray(), "worker.js")

    @Test
    fun createDoesNotResolveOrStartWork() {
        var resolutions = 0
        val engine = FakeEngine()
        val listener = RecordingListener()
        val backend = backend(engine) {
            resolutions += 1
            script()
        }

        backend.create(request, listener)

        assertEquals(0, resolutions)
        assertEquals(0, engine.opens)
        assertEquals(0, listener.started)
    }

    @Test
    fun startResolvesExactlyOnceAndStartsTheHandle() {
        val engine = FakeEngine()
        val listener = RecordingListener()
        val source = script()
        var resolutions = 0
        val backend = backend(engine) {
            resolutions += 1
            source
        }

        val instance = backend.create(request, listener)
        instance.start()

        assertEquals(1, resolutions)
        assertEquals(1, engine.opens)
        assertEquals(request, engine.lastRequest)
        assertEquals(source, engine.lastScript)
        assertEquals(1, engine.handle!!.started)
        assertEquals(0, listener.startFailures.size)
    }

    @Test
    fun missingSourceFailsStartExplicitly() {
        val engine = FakeEngine()
        val listener = RecordingListener()
        val instance = backend(engine) { null }.create(request, listener)

        instance.start()

        assertEquals(0, engine.opens)
        assertEquals(0, engine.handle?.started ?: 0)
        assertEquals(1, listener.startFailures.size)
        assertTrue(listener.startFailures.single().contains("unavailable"))
    }

    @Test
    fun sourceResolutionExceptionFailsStart() {
        val engine = FakeEngine()
        val listener = RecordingListener()
        val instance = backend(engine) { throw IllegalStateException("snapshot revoked") }
            .create(request, listener)

        instance.start()

        assertEquals(0, engine.opens)
        assertEquals(1, listener.startFailures.size)
        assertTrue(listener.startFailures.single().contains("snapshot revoked"))
    }

    @Test
    fun unavailableEngineFailsWithoutResolvingSource() {
        val engine = FakeEngine(isAvailable = false)
        val listener = RecordingListener()
        var resolutions = 0
        val instance = backend(engine) {
            resolutions += 1
            script()
        }.create(request, listener)

        instance.start()

        assertEquals(0, resolutions)
        assertEquals(0, engine.opens)
        assertEquals(1, listener.startFailures.size)
        assertTrue(listener.startFailures.single().contains("unavailable"))
    }

    @Test
    fun engineOpenFailureFailsStart() {
        val engine = FakeEngine().apply { openFailure = IllegalStateException("create rejected") }
        val listener = RecordingListener()
        val instance = backend(engine) { script() }.create(request, listener)

        instance.start()

        assertEquals(1, listener.startFailures.size)
        assertTrue(listener.startFailures.single().contains("create rejected"))
    }

    @Test
    fun handleStartFailureFailsStartAndTerminatesTheHandle() {
        val engine = FakeEngine().apply { startFailure = IllegalStateException("start rejected") }
        val listener = RecordingListener()
        val instance = backend(engine) { script() }.create(request, listener)

        instance.start()

        assertEquals(1, engine.handle!!.started)
        assertEquals(1, engine.handle!!.terminated)
        assertEquals(1, listener.startFailures.size)
        assertTrue(listener.startFailures.single().contains("start rejected"))
    }

    @Test
    fun deliveryBeforeStartIsRetryableAndDoesNotReachTheEngine() {
        val engine = FakeEngine()
        val listener = RecordingListener()
        val instance = backend(engine) { script() }.create(request, listener)

        instance.deliver(9L, WorkerEvent("ping", "data"))

        assertEquals(0, engine.opens)
        assertEquals(1, listener.settled.size)
        assertEquals(9L, listener.settled.single().first)
        assertTrue(listener.settled.single().second is WorkerEventOutcome.RetryableFailure)
    }

    @Test
    fun deliveryForwardsEventAndIdentityAfterStart() {
        val engine = FakeEngine()
        val listener = RecordingListener()
        val instance = backend(engine) { script() }.create(request, listener)
        instance.start()

        instance.deliver(7L, WorkerEvent("ping", "payload"))

        assertEquals(listOf(7L to WorkerEvent("ping", "payload")), engine.handle!!.delivered)
        assertTrue(listener.settled.isEmpty())
    }

    @Test
    fun terminateIsIdempotentAndLaterDeliveryIsRetryable() {
        val engine = FakeEngine()
        val listener = RecordingListener()
        val instance = backend(engine) { script() }.create(request, listener)
        instance.start()

        instance.terminate()
        instance.terminate()

        assertEquals(1, engine.handle!!.terminated)
        instance.deliver(3L, WorkerEvent("ping"))
        assertEquals(1, listener.settled.size)
        assertTrue(listener.settled.single().second is WorkerEventOutcome.RetryableFailure)
    }

    @Test
    fun listenerCallbacksFromTheEngineAreForwardedUnchanged() {
        val listener = RecordingListener()
        val engine = FakeEngine()
        val instance = backend(engine) { script() }.create(request, listener)
        instance.start()
        val handle = engine.handle!!

        handle.reportStarted()
        handle.listener.onStartFailed("ignored after start")
        handle.listener.onEventSettled(4L, WorkerEventOutcome.PermanentFailure("bad"))
        handle.listener.onExited("exit")

        assertEquals(1, listener.started)
        assertEquals(1, listener.startFailures.size)
        assertEquals(WorkerEventOutcome.PermanentFailure("bad"), listener.settled.single().second)
        assertEquals(listOf("exit"), listener.exits)
    }

    @Test
    fun workerScriptCopiesSourceBytesOnInputAndOutput() {
        val input = byteArrayOf(1, 2, 3)
        val script = WorkerScript(input, "worker.js")
        input[0] = 9
        val firstRead = script.bytes
        assertEquals(1.toByte(), firstRead[0])
        firstRead[1] = 9
        assertEquals(listOf(1.toByte(), 2.toByte(), 3.toByte()), script.bytes.toList())
    }

    @Test
    fun workerScriptRejectsOversizedAndUnsafeNames() {
        try {
            WorkerScript(ByteArray(WorkerScript.MAX_SOURCE_BYTES + 1), "worker.js")
            fail("expected oversized script to be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            WorkerScript(ByteArray(0), "")
            fail("expected empty name to be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            WorkerScript(ByteArray(0), "bad name\n")
            fail("expected control character to be rejected")
        } catch (_: IllegalArgumentException) {
        }
        assertNotNull(WorkerScript(ByteArray(0), "worker.js"))
    }

    @Test
    fun terminatingDuringStartSkipsOpeningTheEngine() {
        val engine = FakeEngine()
        val listener = RecordingListener()
        lateinit var instance: WorkerInstance
        val backend = backend(engine) {
            instance.terminate()
            script()
        }
        instance = backend.create(request, listener)
        instance.start()

        assertEquals(0, engine.opens)
        assertTrue(listener.startFailures.isEmpty())
    }
}
