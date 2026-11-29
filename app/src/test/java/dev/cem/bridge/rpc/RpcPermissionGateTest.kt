package dev.cem.bridge.rpc

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.junit.Test

class RpcPermissionGateTest {
    @Test
    fun echoesOnlyTheFixedFixtureValue() {
        val harness = GateHarness()
        val lease = harness.grant()

        assertEchoed(
            harness.dispatch(
                lease,
                payloadJson = testPayloadJson(id = "req-1", params = echoParams("hello")),
            ),
            expectedRequestId = "req-1",
            expectedValue = "hello",
        )
        assertTrue(harness.auditReasons.isEmpty())
    }

    @Test
    fun rejectsUnknownLeaseBeforeDecoding() {
        val harness = GateHarness()
        val binding = testBinding(installation = harness.installation)
        val result = harness.dispatchIngress(testIngress(LeaseId("forged-lease"), binding))

        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.UNKNOWN_LEASE,
            result,
        )
    }

    @Test
    fun rejectsMainAndUnknownWorlds() {
        val harness = GateHarness()
        val lease = harness.grant()

        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.MAIN_WORLD,
            harness.dispatch(lease, world = World.MAIN),
        )
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.WORLD_NOT_ISOLATED,
            harness.dispatch(lease, world = World.UNKNOWN),
        )
    }

    @Test
    fun rejectsExpiredLeaseAtTheExactDeadline() {
        val harness = GateHarness()
        val lease = harness.grant(ttlMillis = 100L)

        harness.clock.now = 1_099L
        assertEchoed(harness.dispatch(lease))

        harness.clock.now = 1_100L
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.EXPIRED_LEASE,
            harness.dispatch(lease),
        )
    }

    @Test
    fun rejectsCrossSessionFrameDocumentProfileAndInstallation() {
        val harness = GateHarness()
        val lease = harness.grant()

        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.SESSION_MISMATCH,
            harness.dispatch(
                lease,
                binding = testBinding(session = "session-2", installation = harness.installation),
            ),
        )
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.FRAME_MISMATCH,
            harness.dispatch(
                lease,
                binding = testBinding(frame = "frame-2", installation = harness.installation),
            ),
        )
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.DOCUMENT_MISMATCH,
            harness.dispatch(
                lease,
                binding = testBinding(document = "document-2", installation = harness.installation),
            ),
        )
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.PROFILE_MISMATCH,
            harness.dispatch(
                lease,
                binding = testBinding(profile = "profile-2", installation = harness.installation),
            ),
        )
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.PROFILE_MISMATCH,
            harness.dispatch(
                lease,
                binding = testBinding(incognito = true, installation = harness.installation),
            ),
        )
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.EXTENSION_MISMATCH,
            harness.dispatch(
                lease,
                binding = testBinding(
                    installation = testInstallation("extension-b", "installation-b"),
                ),
            ),
        )
    }

    @Test
    fun rejectsDisabledInstallationAndDoesNotReviveTheOldLease() {
        val harness = GateHarness()
        val lease = harness.grant()

        assertTrue(harness.table.setInstallationEnabled(harness.installation, false))
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.INSTALLATION_DISABLED,
            harness.dispatch(lease),
        )

        assertTrue(harness.table.setInstallationEnabled(harness.installation, true))
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.GENERATION_MISMATCH,
            harness.dispatch(lease),
        )

        assertEchoed(harness.dispatch(harness.grant()))
    }

    @Test
    fun rejectsAfterGenerationAdvance() {
        val harness = GateHarness()
        val lease = harness.grant()
        val binding = lease.binding

        harness.table.advanceDocumentGeneration(
            binding.session,
            binding.frame,
            binding.document,
        )
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.GENERATION_MISMATCH,
            harness.dispatch(lease),
        )
        assertEchoed(harness.dispatch(harness.grant(binding)))
    }

    @Test
    fun rejectsRevokedLeaseAndRevokedDocument() {
        val harness = GateHarness()
        val lease = harness.grant()
        val binding = lease.binding

        assertTrue(harness.table.revokeLease(lease.leaseId))
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.UNKNOWN_LEASE,
            harness.dispatch(lease),
        )

        val second = harness.grant(binding)
        harness.table.revokeDocument(binding.session, binding.frame, binding.document)
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.UNKNOWN_LEASE,
            harness.dispatch(second),
        )
    }

    @Test
    fun rejectsAfterTableClose() {
        val harness = GateHarness()
        val lease = harness.grant()

        harness.table.close()
        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.TABLE_CLOSED,
            harness.dispatch(lease),
        )
    }

    @Test
    fun rejectsSelfReportedIdentityAndTargetFields() {
        val harness = GateHarness()
        val lease = harness.grant()

        assertRejected(
            harness,
            RpcError.MALFORMED_REQUEST,
            RpcRejectReason.IDENTITY_FIELD,
            harness.dispatch(
                lease,
                payloadJson = testPayloadJson(
                    extraFields = mapOf("extensionId" to JsonPrimitive("extension-b")),
                ),
            ),
        )

        val targetParams = buildJsonObject {
            put("value", "hello")
            put("target", "frame-2")
        }
        assertRejected(
            harness,
            RpcError.MALFORMED_REQUEST,
            RpcRejectReason.IDENTITY_FIELD,
            harness.dispatch(lease, payloadJson = testPayloadJson(params = targetParams)),
        )
    }

    @Test
    fun rejectsUnknownMissingWrongTypeAndInvalidText() {
        val harness = GateHarness()
        val lease = harness.grant()

        assertRejected(
            harness,
            RpcError.MALFORMED_REQUEST,
            RpcRejectReason.UNKNOWN_FIELD,
            harness.dispatch(
                lease,
                payloadJson = testPayloadJson(
                    extraFields = mapOf("note" to JsonPrimitive("x")),
                ),
            ),
        )
        assertRejected(
            harness,
            RpcError.MALFORMED_REQUEST,
            RpcRejectReason.MISSING_FIELD,
            harness.dispatch(lease, payloadJson = testPayloadJson(params = null)),
        )
        assertRejected(
            harness,
            RpcError.MALFORMED_REQUEST,
            RpcRejectReason.WRONG_TYPE,
            harness.dispatch(lease, payloadJson = testPayloadJson(params = JsonPrimitive(1))),
        )

        val controlValue = 0x01.toChar().toString()
        assertRejected(
            harness,
            RpcError.MALFORMED_REQUEST,
            RpcRejectReason.INVALID_TEXT,
            harness.dispatch(
                lease,
                payloadJson = testPayloadJson(
                    params = buildJsonObject {
                        put("value", controlValue)
                    },
                ),
            ),
        )
    }

    @Test
    fun rejectsUnsupportedMethodsAndDuplicateFields() {
        val harness = GateHarness()
        val lease = harness.grant()

        assertRejected(
            harness,
            RpcError.METHOD_NOT_ALLOWED,
            RpcRejectReason.UNSUPPORTED_METHOD,
            harness.dispatch(
                lease,
                payloadJson = testPayloadJson(method = "runtime.getURL"),
            ),
        )
        assertRejected(
            harness,
            RpcError.MALFORMED_REQUEST,
            RpcRejectReason.DUPLICATE_FIELD,
            harness.dispatch(
                lease,
                payloadJson =
                    """{"id":"request-1","method":"fixture.echo","method":"fixture.delete","params":{"value":"hello"}}""",
            ),
        )
    }

    @Test
    fun rejectsOverLimitAndTooDeepRequests() {
        val valueLimited = GateHarness(limits = RpcLimits(maxValueChars = 4))
        val valueLease = valueLimited.grant()
        assertRejected(
            valueLimited,
            RpcError.LIMIT_EXCEEDED,
            RpcRejectReason.FIELD_TOO_LONG,
            valueLimited.dispatch(
                valueLease,
                payloadJson = testPayloadJson(params = echoParams("12345")),
            ),
        )

        val depthLimited = GateHarness()
        val depthLease = depthLimited.grant()
        assertRejected(
            depthLimited,
            RpcError.LIMIT_EXCEEDED,
            RpcRejectReason.NESTING_TOO_DEEP,
            depthLimited.dispatch(depthLease, payloadJson = "[[[[[]]]]]"),
        )

        val jsonLimited = GateHarness(limits = RpcLimits(maxJsonChars = 16))
        val jsonLease = jsonLimited.grant()
        assertRejected(
            jsonLimited,
            RpcError.LIMIT_EXCEEDED,
            RpcRejectReason.REQUEST_TOO_LARGE,
            jsonLimited.dispatch(jsonLease, payloadJson = testPayloadJson()),
        )
    }

    @Test
    fun enforcesPerLeaseFixedWindowRateLimit() {
        val harness = GateHarness(
            limits = RpcLimits(rateLimit = RpcRateLimit(maxRequests = 2, windowMillis = 1_000L)),
        )
        val lease = harness.grant()

        assertEchoed(harness.dispatch(lease))
        assertEchoed(harness.dispatch(lease))
        assertRejected(
            harness,
            RpcError.RATE_LIMITED,
            RpcRejectReason.RATE_LIMITED,
            harness.dispatch(lease),
        )

        harness.clock.now += 1_000L
        assertEchoed(harness.dispatch(lease))
    }

    @Test
    fun rateLimitIsScopedToTheLease() {
        val harness = GateHarness(
            limits = RpcLimits(rateLimit = RpcRateLimit(maxRequests = 1, windowMillis = 1_000L)),
        )
        val first = harness.grant()
        val second = harness.grant(
            testBinding(document = "document-2", installation = harness.installation),
        )

        assertEchoed(harness.dispatch(first))
        assertEchoed(harness.dispatch(second))
        assertRejected(
            harness,
            RpcError.RATE_LIMITED,
            RpcRejectReason.RATE_LIMITED,
            harness.dispatch(first),
        )
    }

    @Test
    fun malformedRequestsConsumeTheRateBudget() {
        val harness = GateHarness(
            limits = RpcLimits(rateLimit = RpcRateLimit(maxRequests = 2, windowMillis = 1_000L)),
        )
        val lease = harness.grant()

        assertRejected(
            harness,
            RpcError.METHOD_NOT_ALLOWED,
            RpcRejectReason.UNSUPPORTED_METHOD,
            harness.dispatch(lease, payloadJson = testPayloadJson(method = "fixture.other")),
        )
        assertEchoed(harness.dispatch(lease))
        assertRejected(
            harness,
            RpcError.RATE_LIMITED,
            RpcRejectReason.RATE_LIMITED,
            harness.dispatch(lease),
        )
    }

    @Test
    fun invalidContextAttemptsDoNotConsumeTheValidLeaseBudget() {
        val harness = GateHarness(
            limits = RpcLimits(rateLimit = RpcRateLimit(maxRequests = 1, windowMillis = 1_000L)),
        )
        val lease = harness.grant()

        assertRejected(
            harness,
            RpcError.INVALID_CONTEXT,
            RpcRejectReason.FRAME_MISMATCH,
            harness.dispatch(
                lease,
                binding = testBinding(frame = "frame-2", installation = harness.installation),
            ),
        )
        assertEchoed(harness.dispatch(lease))
    }
}
