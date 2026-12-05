package dev.cem.host

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChromeExecScriptsTest {
    private val channel = ChromeExecScripts.channelFor("0f8fad5b-d9cb-469f-a165-70867728950e")

    @Test
    fun channelNamesAreStableBoundedGlobals() {
        assertEquals("__cem_x_0f8fad5bd9cb469fa16570867728950e", channel)
        assertEquals(channel, ChromeExecScripts.channelFor("0f8fad5b-d9cb-469f-a165-70867728950e"))
        assertEquals("__cem_x_abc", ChromeExecScripts.channelFor("abc"))
        assertTrue(ChromeExecScripts.channelFor("x".repeat(512)).length <= 128)
    }

    @Test(expected = IllegalArgumentException::class)
    fun channelRejectsEmptyInput() {
        ChromeExecScripts.channelFor("---")
    }

    @Test
    fun metadataKeepsManifestTextAsDataAndRejectsBrokenSurface() {
        val metadata = ChromeExecScripts.metadata("a".repeat(32), "{\"name\":\"x\"}", "not json", true)
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(metadata).jsonObject
        assertEquals("a".repeat(32), parsed["id"]!!.jsonPrimitive.content)
        assertEquals("{\"name\":\"x\"}", parsed["manifestText"]!!.jsonPrimitive.content)
        assertTrue(parsed["storageAllowed"]!!.jsonPrimitive.boolean)
        assertEquals(0, parsed["apiSurface"]!!.jsonObject.size)
    }

    @Test
    fun generatedScriptsStayWithinTheTransferBudget() {
        val install = ChromeExecScripts.installScript(
            "((m, r) => ({}))", "{}", channel,
        )
        assertTrue(install.length < ChromeExecScripts.MAX_SCRIPT_CHARS)
        assertTrue(ChromeExecScripts.drainScript(channel, 8).length < 4_096)
        assertTrue(ChromeExecScripts.deliverScript(channel, "{\"replies\":[],\"events\":[]}").length < 4_096)
        assertTrue(ChromeExecScripts.cleanupScript(channel).length < 1_024)
    }

    @Test
    fun bindScriptSelectsTheChannelBindingWithoutTouchingTheFile() {
        val bind = ChromeExecScripts.bindScript(channel)
        assertTrue(bind.contains("globalThis["))
        assertTrue(bind.contains("globalThis.chrome = c.chrome"))
        assertTrue(bind.contains("'NO_BINDING'"))
    }

    @Test
    fun bindScriptRejectsForeignChannelNames() {
        try {
            ChromeExecScripts.bindScript("bad name")
            throw AssertionError("expected rejection")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun drainScriptAsksForDataNotAString() {
        val script = ChromeExecScripts.drainScript(channel, 8)
        assertFalse(script.contains("JSON.stringify"))
        assertTrue(script.contains("splice(0, 8)"))
    }

    @Test
    fun decodeRequestsAcceptsNumericAndQuotedSequencesAndDropsMalformedRows() {
        val raw = """[[1,"{\"method\":\"storage.local.get\",\"args\":[]}"],["2","{}"],[3],["x","{}"],[4,7],["5","""" + "z".repeat(70_000) + "\"]]"
        val decoded = ChromeExecScripts.decodeRequests(raw, 8)
        assertEquals(listOf(1, 2), decoded.map { it.first })
        assertTrue(decoded[0].second.contains("storage.local.get"))
        assertEquals("{}", decoded[1].second)
    }

    @Test
    fun decodeRequestsIsBoundedAndNeverThrows() {
        assertTrue(ChromeExecScripts.decodeRequests(null, 8).isEmpty())
        assertTrue(ChromeExecScripts.decodeRequests("not json", 8).isEmpty())
        assertTrue(ChromeExecScripts.decodeRequests("{}", 8).isEmpty())
        assertTrue(ChromeExecScripts.decodeRequests("[]", 8).isEmpty())
        val many = (1..40).joinToString(",", "[", "]") { "[\"$it\",\"{}\"]" }
        assertEquals(8, ChromeExecScripts.decodeRequests(many, 8).size)
        assertTrue(ChromeExecScripts.decodeRequests("x".repeat(300 * 1024), 8).isEmpty())
    }

    @Test
    fun payloadEncodesRepliesAndEventsAsJsonArrays() {
        val payload = ChromeExecScripts.payload(
            listOf(1 to """{"value":1}"""),
            listOf("storage.onChanged" to """[{"a":{"newValue":2}},"local"]"""),
        )
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(payload).jsonObject
        val replies = parsed["replies"]!!.jsonArray
        assertEquals(1, replies[0].jsonArray[0].jsonPrimitive.content.toInt())
        assertTrue(replies[0].jsonArray[1].jsonPrimitive.isString)
        assertEquals("storage.onChanged", parsed["events"]!!.jsonArray[0].jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun payloadEscapesQuotesSoItRemainsAValidLiteral() {
        val wire = """{"value":"a\\b\"c\\n"}"""
        val payload = ChromeExecScripts.payload(listOf(1 to wire), emptyList())
        val script = ChromeExecScripts.deliverScript(channel, payload)
        assertTrue(script.contains("const d = " + payload))
        assertNull(Regex("[\u0000-\u0008\u000b\u000c\u000e-\u001f]").find(script))
    }
}
