package dev.cem.bridge.cdp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CdpClientCorrelationTest {
    @Test
    fun correlatesOutOfOrderResponsesById() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(transport)
        try {
            val first = async { client.send("First.call") }
            val second = async { client.send("Second.call") }
            awaitFrames(transport, 2)
            val firstId = transport.sentFrames.first { it.stringValue("method") == "First.call" }.longValue("id")!!
            val secondId = transport.sentFrames.first { it.stringValue("method") == "Second.call" }.longValue("id")!!

            transport.emit(response(secondId, buildJsonObject { put("value", "second") }))
            transport.emit(response(firstId, buildJsonObject { put("value", "first") }))

            assertEquals("first", first.await().stringValue("value"))
            assertEquals("second", second.await().stringValue("value"))
        } finally {
            client.close()
        }
    }

    @Test
    fun surfacesRemoteErrorsAsTypedException() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(transport)
        transport.onSend = { request ->
            transport.emit(
                errorResponse(
                    request.longValue("id")!!,
                    -32601,
                    "Method not found",
                    JsonPrimitive("detail"),
                ),
            )
        }
        try {
            val error = expectFailure(CdpException.Remote::class.java) {
                client.send("Runtime.unknown")
            }
            assertEquals(-32601, error.code)
            assertEquals("Method not found", error.remoteMessage)
            assertEquals("detail", (error.data as JsonPrimitive).content)
        } finally {
            client.close()
        }
    }

    @Test
    fun ignoresLateResponsesAfterTimeout() = runBlocking {
        val transport = FakeCdpTransport()
        val client = CdpClient(
            transport,
            CdpClient.Config(maxPendingRequests = 1, defaultTimeoutMillis = 50),
        )
        try {
            val error = expectFailure(CdpException.Timeout::class.java) {
                client.send("Slow.call")
            }
            assertEquals(1L, error.requestId)
            assertEquals(50L, error.timeoutMillis)
            assertEquals(1, transport.sentFrames.size)

            transport.emit(response(error.requestId, buildJsonObject { put("late", true) }))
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
    fun pendingLimitRejectsBeforeSending() = runBlocking<Unit> {
        val transport = FakeCdpTransport()
        val client = CdpClient(
            transport,
            CdpClient.Config(maxPendingRequests = 1, defaultTimeoutMillis = 10_000),
        )
        try {
            val first = async { client.send("First.call") }
            awaitFrames(transport, 1)
            val error = expectFailure(CdpException.PendingLimit::class.java) {
                client.send("Second.call")
            }
            assertEquals(1, error.limit)
            assertEquals(1, transport.sentFrames.size)

            transport.emit(response(transport.sentFrames.single().longValue("id")!!))
            first.await()
        } finally {
            client.close()
        }
    }

    @Test
    fun concurrentCallersCorrelateUniqueIds() = runBlocking {
        val transport = FakeCdpTransport()
        transport.onSend = { request ->
            val id = request.longValue("id")!!
            val marker = request["params"]?.jsonObject?.get("marker")?.jsonPrimitive?.int
            transport.emit(response(id, buildJsonObject { put("marker", marker) }))
        }
        val client = CdpClient(
            transport,
            CdpClient.Config(
                maxPendingRequests = 256,
                inboundFrameCapacity = 512,
                defaultTimeoutMillis = 10_000,
            ),
        )
        try {
            val results = (0 until 200).map { marker ->
                async(Dispatchers.Default) {
                    client.send("Echo.call", buildJsonObject { put("marker", marker) })
                }
            }.awaitAll()
            assertEquals(200, results.map { (it["marker"] as JsonPrimitive).int }.toSet().size)
            assertEquals(200, transport.sentFrames.map { it.longValue("id") }.toSet().size)
        } finally {
            client.close()
        }
    }
}
