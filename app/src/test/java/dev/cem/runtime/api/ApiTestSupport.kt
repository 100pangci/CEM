package dev.cem.runtime.api

import dev.cem.contract.DocumentKey
import dev.cem.contract.ExecutionScope
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.FrameKey
import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.contract.TransportSessionId
import dev.cem.runtime.storage.StoragePartition
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val TEST_PROFILE_ID: UUID = UUID.fromString("77777777-7777-4777-8777-777777777777")

internal fun testScope(
    extensionId: String = "abcdefghijklmnop",
    generation: Long = 1,
): ExecutionScope = ExecutionScope(
    session = TransportSessionId("test-session"),
    profile = ProfileKey("test-profile"),
    frame = FrameKey("test-frame"),
    document = DocumentKey("test-document"),
    installation = InstallationRef(
        ExtensionInstallation(extensionId, "installation-$extensionId"),
        generation,
    ),
)

internal fun testPartition(extensionId: String = "abcdefghijklmnop"): StoragePartition =
    StoragePartition(TEST_PROFILE_ID, extensionId)

internal class FakeApiCaller(
    override val scope: ExecutionScope = testScope(),
    override val storagePartition: StoragePartition = testPartition(),
    override val trustedContext: Boolean = false,
    override val extensionResourceBase: String? = null,
    override val manifestJson: JsonObject = buildJsonObject { put("version", "1.0") },
    private val resources: Map<String, ByteArray> = emptyMap(),
) : ExtensionApiCaller {
    override fun readExtensionResource(path: String, maxBytes: Long): ByteArray? =
        resources[path]?.takeIf { it.size.toLong() <= maxBytes }

    override fun hasExtensionResource(path: String): Boolean = resources.containsKey(path)
}

internal class DispatchRejected(val code: String) : AssertionError("dispatch rejected: $code")

internal fun dispatch(
    module: RuntimeApiModule,
    caller: ExtensionApiCaller,
    method: String,
    args: JsonArray = JsonArray(emptyList()),
    granted: Set<String> = setOf("storage", "alarms", "contextMenus"),
): ApiResult {
    val dispatcher = ApiDispatcher(module.routes()) { _, permission -> permission in granted }
    val wire = buildJsonObject {
        put("method", method)
        put("args", args)
    }.toString()
    return dispatcher.dispatch(caller, wire, { code -> throw DispatchRejected(code) }) { authority, operation, parsed ->
        operation.invoke(authority, parsed)
    }
}

internal fun dispatchRejection(
    module: RuntimeApiModule,
    caller: ExtensionApiCaller,
    method: String,
    args: JsonArray = JsonArray(emptyList()),
    granted: Set<String> = setOf("storage", "alarms", "contextMenus"),
): String {
    return try {
        dispatch(module, caller, method, args, granted)
        throw AssertionError("expected a dispatcher rejection")
    } catch (rejected: DispatchRejected) {
        rejected.code
    }
}
