package dev.cem.host.execution

import dev.cem.bridge.cdp.ChromeLocalCdpTransport
import kotlinx.coroutines.CancellationException

/**
 * Safe same-process connection route for the CDP execution backend.
 *
 * [ChromeLocalCdpTransport] connects only to the fixed `chrome_devtools_remote` abstract socket
 * of the current process and verifies the kernel peer UID/PID. It does not discover DevTools,
 * change Chrome settings, forward ports or select targets. The host adapter must already have
 * verified the Chrome package, signer, ABI and exact build before minting [grant].
 *
 * This object is used only by the opt-in debug ChromeCdpLab entry for backend verification. It is
 * not called by ChromeModule, RuntimeExecutionBridge or any production capability path. Normal
 * tabs and privileged host targets have no grant and remain unavailable until independent device
 * verification establishes a trusted mapping.
 */
internal object CdpExecutionHost {
    suspend fun connect(
        grant: CdpExecutionGrant,
        config: CdpExecutionBackend.Config = CdpExecutionBackend.Config(),
    ): CdpExecutionBackend {
        val transport = try {
            ChromeLocalCdpTransport.connect()
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
        return try {
            CdpExecutionBackend.connect(transport, grant, config)
        } catch (failure: Throwable) {
            runCatching { transport.close() }
            throw failure
        }
    }
}
