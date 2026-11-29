package dev.cem.bridge.cdp

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CdpClientLifecycleTest {
    @Test
    fun callerCancellationRemovesPendingAndReleasesCapacity() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(
            transport,
            CdpClient.Config(maxPendingRequests = 1, defaultTimeoutMillis = 10_000),
        )
        try {
            val job = launch { client.send("Slow.call") }
            awaitFrames(transport, 1)
            job.cancelAndJoin()
            assertEquals(1, transport.sentFrames.size)

            transport.emit(response(1L))
            assertTrue(client.isOpen)

            transport.onSend = { request ->
                transport.emit(response(request.longValue("id")!!, buildJsonObject { put("ok", true) }))
            }
            val next = client.send("Next.call")
            assertEquals(true, (next["ok"] as JsonPrimitive).boolean)
            assertEquals(2, transport.sentFrames.size)
        } finally {
            client.close()
        }
    }

    @Test
    fun closeFailsPendingAndIsIdempotent() = runBlocking<Unit> {
        val transport = FakeCdpTransport()
        val client = CdpClient(transport)
        val closed = CompletableDeferred<CdpException>()
        try {
            client.addCloseListener { closed.complete(it) }
            val pending = async {
                expectFailure(CdpException.Closed::class.java) { client.send("Pending.call") }
            }
            awaitFrames(transport, 1)

            client.close()
            client.close()

            pending.await()
            assertTrue(closed.await() is CdpException.Closed)
            assertFalse(client.isOpen)
            assertEquals(1, transport.transportCloseCount)
            expectFailure(CdpException.Closed::class.java) { client.send("After.close") }
        } finally {
            client.close()
        }
    }

    @Test
    fun disconnectFailsPendingAndNeverReplays() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(transport)
        val closed = CompletableDeferred<CdpException>()
        try {
            client.addCloseListener { closed.complete(it) }
            val pending = async {
                expectFailure(CdpException.Disconnected::class.java) { client.send("Pending.call") }
            }
            awaitFrames(transport, 1)

            transport.disconnect("gone")
            transport.disconnect("again")

            pending.await()
            assertTrue(closed.await() is CdpException.Disconnected)
            assertEquals(1, transport.sentFrames.size)
            expectFailure(CdpException.Disconnected::class.java) { client.send("No.retry") }
            assertEquals(1, transport.sentFrames.size)
            assertEquals(0, transport.transportCloseCount)
        } finally {
            client.close()
        }
    }

    @Test
    fun malformedFrameIsFatal() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(transport)
        val closed = CompletableDeferred<CdpException>()
        try {
            client.addCloseListener { closed.complete(it) }
            val pending = async {
                expectFailure(CdpException.ProtocolViolation::class.java) { client.send("Pending.call") }
            }
            awaitFrames(transport, 1)

            transport.emitRaw("{not json")

            pending.await()
            assertTrue(closed.await() is CdpException.ProtocolViolation)
            assertFalse(client.isOpen)
        } finally {
            client.close()
        }
    }

    @Test
    fun excessiveJsonNestingIsFatalBeforeParsing() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(
            transport,
            CdpClient.Config(maxJsonDepth = 4, defaultTimeoutMillis = 10_000),
        )
        try {
            val pending = async {
                expectFailure(CdpException.ProtocolViolation::class.java) { client.send("Pending.call") }
            }
            awaitFrames(transport, 1)

            transport.emitRaw("[".repeat(5) + "0" + "]".repeat(5))

            pending.await()
            assertFalse(client.isOpen)
        } finally {
            client.close()
        }
    }

    @Test
    fun inboundQueueOverflowIsFatal() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(
            transport,
            CdpClient.Config(inboundFrameCapacity = 1, defaultTimeoutMillis = 10_000),
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CompletableDeferred<CdpException>()
        client.addCloseListener { closed.complete(it) }
        client.addEventListener { _ ->
            entered.countDown()
            try {
                release.await()
            } catch (_: InterruptedException) {
                // Test teardown.
            }
        }
        try {
            transport.emit(event("First.event"))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            transport.emit(event("Second.event"))
            transport.emit(event("Third.event"))

            val error = withTimeout(2_000) { closed.await() }
            assertTrue(error is CdpException.InboundQueueFull)
            assertEquals(1, (error as CdpException.InboundQueueFull).limit)
            assertFalse(client.isOpen)
        } finally {
            release.countDown()
            client.close()
        }
    }

    @Test
    fun inboundCharacterBudgetIsEnforced() = runBlocking {
        val transport = FakeCdpTransport()
        val second = event("Second.event", params = buildJsonObject { put("pad", "a".repeat(64)) })
        val third = event("Third.event", params = buildJsonObject { put("pad", "b".repeat(64)) })
        val secondChars = second.toString().length.toLong()
        val thirdChars = third.toString().length.toLong()
        val budget = secondChars + thirdChars - 1

        val client = CdpClient(
            transport,
            CdpClient.Config(
                inboundFrameCapacity = 16,
                maxInboundFrameChars = maxOf(secondChars, thirdChars).toInt(),
                maxQueuedInboundChars = budget,
                defaultTimeoutMillis = 10_000,
            ),
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CompletableDeferred<CdpException>()
        client.addCloseListener { closed.complete(it) }
        client.addEventListener { _ ->
            entered.countDown()
            try {
                release.await()
            } catch (_: InterruptedException) {
                // Test teardown.
            }
        }
        try {
            transport.emit(event("First.event"))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            transport.emit(second)
            transport.emit(third)

            val error = withTimeout(2_000) { closed.await() }
            assertTrue(error is CdpException.InboundBudgetExceeded)
            val budgetError = error as CdpException.InboundBudgetExceeded
            assertEquals(budget, budgetError.limitChars)
            assertTrue(budgetError.usedChars > budget)
            assertFalse(client.isOpen)
        } finally {
            release.countDown()
            client.close()
        }
    }

    @Test
    fun defaultInboundLimitsAreConservative() {
        val config = CdpClient.Config()
        assertTrue(config.inboundFrameCapacity <= 64)
        assertTrue(config.maxInboundFrameChars <= 1 * 1024 * 1024)
        assertTrue(config.maxQueuedInboundChars <= 2L * 1024 * 1024)
        assertTrue(config.maxQueuedInboundChars >= config.maxInboundFrameChars)
        assertTrue(
            config.maxQueuedInboundChars <
                config.inboundFrameCapacity.toLong() * config.maxInboundFrameChars,
        )
    }

    @Test
    fun listenerFailureDoesNotStopEventDelivery() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(transport)
        val received = Channel<CdpEvent>(Channel.UNLIMITED)
        try {
            client.addEventListener { throw IllegalStateException("boom") }
            client.addEventListener { received.trySend(it) }

            transport.emit(event("One.event"))
            transport.emit(event("Two.event"))

            val first = withTimeout(2_000) { received.receive() }
            val second = withTimeout(2_000) { received.receive() }
            assertEquals("One.event", first.method)
            assertEquals("Two.event", second.method)
            assertTrue(client.isOpen)
        } finally {
            received.close()
            client.close()
        }
    }

    @Test
    fun frameLimitsAreTypedAndBounded() = runBlocking {
        val outboundTransport = FakeCdpTransport()
        val outboundClient = CdpClient(
            outboundTransport,
            CdpClient.Config(maxOutboundFrameChars = 64),
        )
        try {
            val error = expectFailure(CdpException.FrameTooLarge::class.java) {
                outboundClient.send("Long.call", buildJsonObject { put("data", "x".repeat(200)) })
            }
            assertEquals(CdpException.FrameTooLarge.Direction.OUTBOUND, error.direction)
            assertTrue(outboundTransport.sentFrames.isEmpty())
            assertTrue(outboundClient.isOpen)
        } finally {
            outboundClient.close()
        }

        val inboundTransport = FakeCdpTransport()
        val inboundClient = CdpClient(
            inboundTransport,
            CdpClient.Config(maxInboundFrameChars = 16),
        )
        try {
            val pending = async {
                expectFailure(CdpException.FrameTooLarge::class.java) { inboundClient.send("Pending.call") }
            }
            awaitFrames(inboundTransport, 1)
            inboundTransport.emitRaw("{\"method\":\"An.event.that.is.too.long\"}")
            val error = pending.await()
            assertEquals(CdpException.FrameTooLarge.Direction.INBOUND, error.direction)
        } finally {
            inboundClient.close()
        }
    }

    @Test
    fun listenersAfterCloseBehavePredictably() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(transport)
        client.close()

        val immediate = CompletableDeferred<CdpException>()
        val subscription = client.addCloseListener { immediate.complete(it) }
        assertTrue(withTimeout(1_000) { immediate.await() } is CdpException.Closed)
        subscription.close()
        expectFailure(CdpException.Closed::class.java) { client.addEventListener { } }
        assertEquals(1, transport.transportCloseCount)
    }
}
