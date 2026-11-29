package dev.cem.bridge.cdp

import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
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

class CdpClientSessionTest {
    @Test
    fun sessionHandleRoutesCommandsAndFiltersEvents() = runBlocking<Unit> {
        val transport = FakeCdpTransport()
        val client = CdpClient(transport)
        try {
            val sessionA = client.session("session-a")
            val sessionB = client.session("session-b")
            val eventsA = Channel<CdpEvent>(Channel.UNLIMITED)
            val eventsB = Channel<CdpEvent>(Channel.UNLIMITED)
            sessionA.addEventListener { eventsA.trySend(it) }
            sessionB.addEventListener { eventsB.trySend(it) }

            val call = async {
                sessionA.send("Page.navigate", buildJsonObject { put("url", "about:blank") })
            }
            awaitFrames(transport, 1)
            val sent = transport.sentFrames.single()
            assertEquals("session-a", sent.stringValue("sessionId"))
            assertEquals("Page.navigate", sent.stringValue("method"))

            transport.emit(event("Page.loadEventFired", sessionId = "session-a"))
            transport.emit(event("Page.loadEventFired", sessionId = "session-b"))
            val observedA = withTimeout(2_000) { eventsA.receive() }
            val observedB = withTimeout(2_000) { eventsB.receive() }
            assertEquals("session-a", observedA.sessionId)
            assertEquals("session-b", observedB.sessionId)

            transport.emit(response(sent.longValue("id")!!, sessionId = "session-a"))
            call.await()
        } finally {
            client.close()
        }
    }

    @Test
    fun detachedSessionFailsOnlyItsPendingCalls() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(transport)
        try {
            val sessionA = client.session("session-a")
            val sessionB = client.session("session-b")
            val callA = async {
                expectFailure(CdpException.SessionClosed::class.java) { sessionA.send("A.call") }
            }
            val callB = async { sessionB.send("B.call") }
            awaitFrames(transport, 2)
            val bId = transport.sentFrames.first { it.stringValue("method") == "B.call" }.longValue("id")!!

            transport.emit(
                event(
                    "Target.detachedFromTarget",
                    params = buildJsonObject { put("sessionId", "session-a") },
                    sessionId = "root",
                ),
            )
            callA.await()
            expectFailure(CdpException.SessionClosed::class.java) { sessionA.send("A2.call") }

            transport.emit(response(bId, buildJsonObject { put("ok", true) }, sessionId = "session-b"))
            assertEquals(true, (callB.await()["ok"] as JsonPrimitive).boolean)
            assertTrue(client.isOpen)
            assertTrue(sessionA.isDetached)
            assertFalse(sessionB.isDetached)
        } finally {
            client.close()
        }
    }

    @Test
    fun responseWithWrongSessionIsProtocolViolation() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(transport)
        try {
            val call = async {
                expectFailure(CdpException.ProtocolViolation::class.java) {
                    client.send("Page.call", sessionId = "session-a")
                }
            }
            awaitFrames(transport, 1)
            transport.emit(
                response(
                    transport.sentFrames.single().longValue("id")!!,
                    sessionId = "session-b",
                ),
            )
            call.await()
            assertFalse(client.isOpen)
        } finally {
            client.close()
        }
    }
}
