package dev.cem.bridge.rpc

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals

internal class FakeClock(var now: Long = 1_000L) : RpcClock {
    override fun nowMillis(): Long = now
}

internal fun testInstallation(
    extensionId: String = "extension-a",
    installationId: String = "installation-a",
): ExtensionInstallation = ExtensionInstallation(extensionId, installationId)

internal fun testBinding(
    session: String = "session-1",
    frame: String = "frame-1",
    document: String = "document-1",
    profile: String = "profile-1",
    incognito: Boolean = false,
    installation: ExtensionInstallation = testInstallation(),
): LeaseBinding = LeaseBinding(
    session = TransportSessionId(session),
    frame = FrameKey(frame),
    document = DocumentKey(document),
    profile = ProfileKey(profile, incognito),
    installation = installation,
)

internal fun testIngress(
    leaseId: LeaseId,
    binding: LeaseBinding,
    world: World = World.ISOLATED,
): HostIngress = HostIngress(
    leaseId = leaseId,
    world = world,
    session = binding.session,
    frame = binding.frame,
    document = binding.document,
    profile = binding.profile,
    installation = binding.installation,
)

internal fun echoParams(value: String): JsonElement = buildJsonObject {
    put("value", value)
}

internal fun testPayloadJson(
    id: String? = "request-1",
    method: String? = RpcFixture.ECHO_METHOD,
    params: JsonElement? = echoParams("hello"),
    extraFields: Map<String, JsonElement> = emptyMap(),
): String {
    val root = buildJsonObject {
        if (id != null) put("id", id)
        if (method != null) put("method", method)
        if (params != null) put("params", params)
        for ((key, value) in extraFields) {
            put(key, value)
        }
    }
    return root.toString()
}

internal class GateHarness(
    startMillis: Long = 1_000L,
    maxActiveLeases: Int = 64,
    private val maxLeaseTtlMillis: Long = 60_000L,
    val limits: RpcLimits = RpcLimits(),
) {
    val clock = FakeClock(startMillis)
    val table = HostContextTable(clock, maxActiveLeases, maxLeaseTtlMillis)
    val auditReasons = ArrayList<RpcRejectReason>()
    val gate = RpcPermissionGate(table, limits, RpcAuditSink { auditReasons += it.reason })
    val installation = testInstallation()

    init {
        table.registerInstallation(installation)
    }

    fun grant(
        binding: LeaseBinding = testBinding(installation = installation),
        ttlMillis: Long = 30_000L,
        world: World = World.ISOLATED,
    ): LeaseHandle = when (val result = table.provision(binding, world, ttlMillis)) {
        is LeaseGrant.Granted -> result.lease
        is LeaseGrant.Denied -> error("unexpected lease denial: ${result.reason}")
    }

    fun dispatch(
        lease: LeaseHandle,
        binding: LeaseBinding = lease.binding,
        payloadJson: String = testPayloadJson(),
        world: World = World.ISOLATED,
    ): RpcDispatchResult = gate.dispatch(
        testIngress(lease.leaseId, binding, world),
        UntrustedJsPayload.fromJson(payloadJson),
    )

    fun dispatchIngress(ingress: HostIngress, payloadJson: String = testPayloadJson()): RpcDispatchResult =
        gate.dispatch(ingress, UntrustedJsPayload.fromJson(payloadJson))
}

internal fun assertRejected(
    harness: GateHarness,
    expectedError: RpcError,
    expectedReason: RpcRejectReason,
    result: RpcDispatchResult,
) {
    val rejected = result as RpcDispatchResult.Rejected
    assertEquals(expectedError, rejected.error)
    assertEquals(expectedReason, harness.auditReasons.last())
}

internal fun assertEchoed(
    result: RpcDispatchResult,
    expectedRequestId: String = "request-1",
    expectedValue: String = "hello",
) {
    val echoed = result as RpcDispatchResult.Echoed
    assertEquals(expectedRequestId, echoed.requestId)
    assertEquals(expectedValue, echoed.value)
}
