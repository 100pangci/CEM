package dev.cem.runtime.install

import dev.cem.runtime.install.crx.storeNetwork
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class StoreNetworkTest {
    @Test fun distinguishesNetworkFailuresWithoutSurfacingRawDetails() {
        for ((failure, error) in listOf(
            InstallFailure.STORE_DNS to UnknownHostException("name"),
            InstallFailure.STORE_TIMEOUT to SocketTimeoutException("address"),
            InstallFailure.STORE_TLS to SSLHandshakeException("certificate"),
            InstallFailure.STORE_NETWORK to ConnectException("socket"),
        )) {
            val mapped = runCatching { storeNetwork { throw error } }.exceptionOrNull() as InstallException
            assertEquals(failure, mapped.failure)
            assertEquals("official store network request failed", mapped.message)
        }
    }

    @Test fun interruptionAndPackageRejectionKeepTheirOriginalReason() {
        val interrupted = InterruptedIOException()
        val rejected = InstallException(InstallFailure.CRX_SIGNATURE_REJECTED, "rejected")
        for (error in listOf(interrupted, rejected)) {
            assertSame(error, runCatching { storeNetwork { throw error } }.exceptionOrNull())
        }
    }
}
