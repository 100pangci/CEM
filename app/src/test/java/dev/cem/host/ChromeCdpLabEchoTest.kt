package dev.cem.host

import dev.cem.bridge.rpc.DocumentKey as RpcDocumentKey
import dev.cem.bridge.rpc.ExtensionInstallation
import dev.cem.bridge.rpc.FrameKey as RpcFrameKey
import dev.cem.bridge.rpc.LeaseBinding
import dev.cem.bridge.rpc.ProfileKey as RpcProfileKey
import dev.cem.bridge.rpc.RpcDispatchResult
import dev.cem.bridge.rpc.TransportSessionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChromeCdpLabEchoTest {
    private val binding = LeaseBinding(TransportSessionId("session"), RpcFrameKey("frame"),
        RpcDocumentKey("loader"), RpcProfileKey("disposable", incognito = true), labEchoInstallation("attempt"))
    private val request = """{"id":"42","method":"fixture.echo","params":{"value":"hello"}}"""

    @Test fun authorizesOneEchoAndRequiresRevokedReplayToFail() {
        assertEquals(RpcDispatchResult.Echoed("42", "hello"), runAuthorizedLabEcho(binding, request))
    }

    @Test fun rejectsNormalProfilesOtherInstallationsAndNonFixtureMethods() {
        assertNull(runAuthorizedLabEcho(binding.copy(profile = RpcProfileKey("ordinary")), request))
        assertNull(runAuthorizedLabEcho(binding.copy(installation = ExtensionInstallation("other", "attempt")), request))
        assertNull(runAuthorizedLabEcho(binding, request.replace("fixture.echo", "storage.local.get")))
        assertNull(runAuthorizedLabEcho(binding, request.replace("\"id\":", "\"frameId\":")))
    }
}
