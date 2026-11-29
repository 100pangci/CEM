package dev.cem.host

import dev.cem.bridge.cdp.CdpEvent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChromeCdpBindingIngressTest {
    @Test fun requiresAnIsolatedContextFromTheExpectedFrameAndSession() = runBlocking {
        val gate = ingress()
        gate.onEvent(binding()) // No browser attestation yet.
        gate.onEvent(context(session = "foreign"))
        gate.onEvent(context(frame = "other-frame"))
        gate.onEvent(context(main = true))
        gate.onEvent(binding())
        assertFalse(gate.hasReceipt())

        gate.onEvent(context())
        assertEquals(ChromeCdpBindingIngress.Context(19, "context-19"), gate.awaitContext())
        gate.onEvent(binding(session = "foreign"))
        gate.onEvent(binding(contextId = 20))
        gate.onEvent(binding(payload = "wrong"))
        gate.onEvent(binding(name = "wrong"))
        assertFalse(gate.hasReceipt())
        gate.onEvent(binding())
        assertEquals("challenge", gate.awaitMessage())
    }

    @Test fun destructionAndNavigationRevokeReceiptsAndRejectReusedIds() = runBlocking {
        val invalidate = listOf(
            CdpEvent("session", "Runtime.executionContextsCleared", null),
            CdpEvent("session", "Runtime.executionContextDestroyed", buildJsonObject { put("executionContextUniqueId", "context-19") }),
            CdpEvent("session", "Page.frameNavigated", buildJsonObject { put("frame", buildJsonObject { put("id", "frame") }) }),
            CdpEvent("session", "Page.frameDetached", buildJsonObject { put("frameId", "frame") }),
            context(unique = "ambiguous-second-context"),
        )
        for (event in invalidate) {
            val gate = ingress()
            gate.onEvent(context())
            gate.onEvent(binding())
            assertTrue(gate.hasReceipt())
            gate.onEvent(event)
            gate.onEvent(context(unique = "reused-context-number"))
            gate.onEvent(binding())
            assertNull(gate.awaitMessage())
        }
    }

    private fun ingress() = ChromeCdpBindingIngress("session", "frame", "world", "binding", "challenge")

    private fun context(session: String = "session", frame: String = "frame", main: Boolean = false, unique: String = "context-19") =
        CdpEvent(session, "Runtime.executionContextCreated", buildJsonObject {
            put("context", buildJsonObject {
                put("name", "world")
                put("id", 19)
                put("uniqueId", unique)
                put("auxData", buildJsonObject {
                    put("frameId", frame)
                    put("isDefault", main)
                    put("type", if (main) "default" else "isolated")
                })
            })
        })

    private fun binding(session: String = "session", contextId: Int = 19, payload: String = "challenge", name: String = "binding") =
        CdpEvent(session, "Runtime.bindingCalled", buildJsonObject {
            put("executionContextId", contextId)
            put("name", name)
            put("payload", payload)
        })
}
