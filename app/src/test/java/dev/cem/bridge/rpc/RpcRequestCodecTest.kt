package dev.cem.bridge.rpc

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RpcRequestCodecTest {
    private val limits = RpcLimits()
    private val backslash: Char = 0x5C.toChar()

    private fun decode(json: String, customLimits: RpcLimits = limits): RpcDecodeResult =
        RpcRequestCodec.decode(UntrustedJsPayload.fromJson(json), customLimits)

    private fun assertInvalid(
        expected: RpcRejectReason,
        json: String,
        customLimits: RpcLimits = limits,
    ) {
        val result = decode(json, customLimits)
        assertTrue("expected $expected but was $result", result is RpcDecodeResult.Invalid)
        assertEquals(expected, (result as RpcDecodeResult.Invalid).reason)
    }

    private fun assertEchoValue(expected: String, value: String) {
        val result = decode(testPayloadJson(params = echoParams(value)))
        assertEquals(expected, (result as RpcDecodeResult.Valid).value)
    }

    @Test
    fun acceptsOnlyStrictFixtureEcho() {
        val result = decode(testPayloadJson())
        val valid = result as RpcDecodeResult.Valid
        assertEquals("request-1", valid.requestId)
        assertEquals("hello", valid.value)
    }

    @Test
    fun acceptsEmptySupplementaryAndEscapedValues() {
        assertEchoValue("", "")
        assertEchoValue("😀", "😀")

        val escaped = decode(
            "{\"id\":\"request-1\",\"method\":\"fixture.echo\",\"params\":{\"value\":\"" +
                backslash + "u0068i\"}}",
        )
        assertEquals("hi", (escaped as RpcDecodeResult.Valid).value)
    }

    @Test
    fun doesNotTreatBracesOrQuotesInsideStringsAsStructure() {
        assertEchoValue("{[}]", "{[}]")
        assertEchoValue("a\"b\\c", "a\"b\\c")
    }

    @Test
    fun rejectsMissingRequiredFields() {
        assertInvalid(RpcRejectReason.MISSING_FIELD, testPayloadJson(id = null))
        assertInvalid(RpcRejectReason.MISSING_FIELD, testPayloadJson(method = null))
        assertInvalid(RpcRejectReason.MISSING_FIELD, testPayloadJson(params = null))
    }

    @Test
    fun rejectsWrongTypes() {
        assertInvalid(RpcRejectReason.WRONG_TYPE, testPayloadJson(params = JsonPrimitive(1)))
        assertInvalid(
            RpcRejectReason.WRONG_TYPE,
            testPayloadJson(
                params = buildJsonObject {
                    put("value", 1)
                },
            ),
        )
        assertInvalid(
            RpcRejectReason.WRONG_TYPE,
            """{"id":1,"method":"fixture.echo","params":{"value":"x"}}""",
        )
        assertInvalid(
            RpcRejectReason.WRONG_TYPE,
            """{"id":"request-1","method":1,"params":{"value":"x"}}""",
        )
        assertInvalid(
            RpcRejectReason.WRONG_TYPE,
            """{"id":"request-1","method":"fixture.echo","params":null}""",
        )
    }

    @Test
    fun rejectsUnknownIdentityAndPrototypeFields() {
        assertInvalid(
            RpcRejectReason.UNKNOWN_FIELD,
            testPayloadJson(extraFields = mapOf("note" to JsonPrimitive("x"))),
        )
        assertInvalid(
            RpcRejectReason.IDENTITY_FIELD,
            testPayloadJson(extraFields = mapOf("extensionId" to JsonPrimitive("ext-b"))),
        )
        assertInvalid(
            RpcRejectReason.IDENTITY_FIELD,
            testPayloadJson(extraFields = mapOf("EXTENSIONID" to JsonPrimitive("ext-b"))),
        )
        assertInvalid(
            RpcRejectReason.IDENTITY_FIELD,
            testPayloadJson(
                params = buildJsonObject {
                    put("value", "x")
                    put("target", "frame-2")
                },
            ),
        )
        assertInvalid(
            RpcRejectReason.MALFORMED_PAYLOAD,
            testPayloadJson(extraFields = mapOf("__proto__" to JsonPrimitive("x"))),
        )
    }

    @Test
    fun rejectsMethodsOtherThanTheFixedFixture() {
        assertInvalid(
            RpcRejectReason.UNSUPPORTED_METHOD,
            testPayloadJson(method = "fixture.echo2"),
        )
        assertInvalid(
            RpcRejectReason.UNSUPPORTED_METHOD,
            testPayloadJson(method = "runtime.getURL"),
        )
    }

    @Test
    fun rejectsControlAndMalformedUnicodeText() {
        assertInvalid(RpcRejectReason.INVALID_TEXT, testPayloadJson(id = ""))
        assertInvalid(RpcRejectReason.INVALID_TEXT, testPayloadJson(id = "bad id"))
        assertInvalid(
            RpcRejectReason.INVALID_TEXT,
            """{"id":"request-1","method":"fixture.echo","params":{"value":"\u0001"}}""",
        )
        assertInvalid(
            RpcRejectReason.INVALID_TEXT,
            """{"id":"request-1","method":"fixture.echo","params":{"value":"\ud800"}}""",
        )
        val escapedLineSeparator =
            "{\"id\":\"request-1\",\"method\":\"fixture.echo\",\"params\":{\"value\":\"" +
                backslash + "u2028\"}}"
        assertInvalid(RpcRejectReason.INVALID_TEXT, escapedLineSeparator)
    }

    @Test
    fun rejectsOversizedFieldsAndBudgets() {
        assertInvalid(
            RpcRejectReason.FIELD_TOO_LONG,
            testPayloadJson(id = "a".repeat(limits.maxRequestIdChars + 1)),
        )
        assertInvalid(
            RpcRejectReason.FIELD_TOO_LONG,
            testPayloadJson(params = echoParams("x".repeat(limits.maxValueChars + 1))),
        )
        val longKey = "k".repeat(limits.maxKeyChars + 1)
        assertInvalid(
            RpcRejectReason.FIELD_TOO_LONG,
            testPayloadJson(extraFields = mapOf(longKey to JsonPrimitive("x"))),
        )

        val tinyBudget = RpcLimits(maxRequestChars = 16)
        assertInvalid(
            RpcRejectReason.REQUEST_TOO_LARGE,
            testPayloadJson(params = echoParams("x".repeat(32))),
            tinyBudget,
        )

        val tinyJson = RpcLimits(maxJsonChars = 16)
        assertInvalid(RpcRejectReason.REQUEST_TOO_LARGE, testPayloadJson(), tinyJson)
    }

    @Test
    fun rejectsTooManyFields() {
        val tightTopLevel = RpcLimits(maxTopLevelFields = 3)
        assertInvalid(
            RpcRejectReason.TOO_MANY_FIELDS,
            testPayloadJson(extraFields = mapOf("note" to JsonPrimitive("x"))),
            tightTopLevel,
        )

        val tightParams = RpcLimits(maxParamFields = 1)
        assertInvalid(
            RpcRejectReason.TOO_MANY_FIELDS,
            testPayloadJson(
                params = buildJsonObject {
                    put("value", "x")
                    put("note", "y")
                },
            ),
            tightParams,
        )
    }

    @Test
    fun rejectsDuplicateKeysBeforeTheTreeParserCanKeepTheLastValue() {
        assertInvalid(
            RpcRejectReason.DUPLICATE_FIELD,
            """{"id":"request-1","method":"fixture.echo","method":"fixture.delete","params":{"value":"hello"}}""",
        )
        assertInvalid(
            RpcRejectReason.DUPLICATE_FIELD,
            """{"id":"request-1","id":"other","method":"fixture.echo","params":{"value":"hello"}}""",
        )
        assertInvalid(
            RpcRejectReason.DUPLICATE_FIELD,
            """{"id":"request-1","method":"fixture.echo","params":{"value":"a","value":"b"}}""",
        )
        val escapedDuplicate =
            "{\"id\":\"request-1\",\"" +
                backslash + "u0069d\":\"other\",\"method\":\"fixture.echo\"," +
                "\"params\":{\"value\":\"hello\"}}"
        assertInvalid(RpcRejectReason.DUPLICATE_FIELD, escapedDuplicate)
    }

    @Test
    fun rejectsExcessiveDepthBeforeParsing() {
        val deep = buildString {
            repeat(5_000) { append('[') }
            repeat(5_000) { append(']') }
        }
        assertInvalid(RpcRejectReason.NESTING_TOO_DEEP, deep)
        assertInvalid(RpcRejectReason.NESTING_TOO_DEEP, "[[[[[]]]]]")
    }

    @Test
    fun rejectsNonJsonObjectsAndStrictParserViolations() {
        assertInvalid(RpcRejectReason.MALFORMED_PAYLOAD, "")
        assertInvalid(RpcRejectReason.MALFORMED_PAYLOAD, "[]")
        assertInvalid(RpcRejectReason.MALFORMED_PAYLOAD, "\"value\"")
        assertInvalid(RpcRejectReason.MALFORMED_PAYLOAD, "null")
        assertInvalid(RpcRejectReason.MALFORMED_PAYLOAD, testPayloadJson() + "x")
        assertInvalid(
            RpcRejectReason.MALFORMED_PAYLOAD,
            """{"id":"request-1","method":"fixture.echo","params":{"value":"hello"},}""",
        )
        assertInvalid(
            RpcRejectReason.MALFORMED_PAYLOAD,
            """{"id":"request-1","method":"fixture.echo","params":{"value":"hello"}} // comment""",
        )
    }
}
