package dev.cem.runtime.install.crx

import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Official offer validation and download-integrity tests.
 *
 * The offer attributes are validated by [ChromeWebStore.requireOffer] and the
 * download path by [ChromeWebStore.openOffer]; both are plain JVM code. The
 * Android XmlPullParser shape of the real update2 response is device-covered by
 * `InstallationSmoke`, which downloads from the official endpoints. A fake
 * [HttpsURLConnection] keeps these tests offline, and no CRX is executed.
 */
class ChromeWebStoreUpdateTest {
    private val payload = ByteArray(13) { index -> (index + 1).toByte() }
    private val payloadHash = sha256(payload)
    private val packageUrl =
        "https://clients2.googleusercontent.com/crx/blobs/abc123/package_1.crx"

    private fun offer(
        version: String = "2.0",
        url: String = packageUrl,
        hash: String = payloadHash,
        size: String = payload.size.toString(),
    ): ChromeWebStore.Offer = ChromeWebStore.requireOffer(url, hash, size, version)

    @Test fun validatedOfferStreamsTheIntegrityCheckedDownload() {
        val connections = mutableListOf<FakeConnection>()
        val connection: (URL) -> HttpsURLConnection = { url ->
            FakeConnection(
                url,
                200,
                payload,
                headers = mapOf("Content-Length" to payload.size.toString()),
            ).also { connections += it }
        }

        ChromeWebStore.openOffer(offer(), "1.0", connection).use { input ->
            assertArrayEquals(payload, input.readBytes())
        }

        assertEquals(1, connections.size)
        assertEquals(packageUrl, connections[0].url.toString())
        assertTrue(connections.all { it.disconnected })
    }

    @Test fun sameVersionAndDowngradeNeverStartADownload() {
        for ((installed, offered, failure) in listOf(
            Triple("2.0", "2.0", InstallFailure.STORE_NO_UPDATE),
            Triple("2.0", "1.9", InstallFailure.STORE_UNAVAILABLE),
        )) {
            val connections = mutableListOf<FakeConnection>()
            val error = runCatching {
                ChromeWebStore.openOffer(
                    offer(version = offered),
                    installed,
                    downloadFactory(connections),
                )
            }.exceptionOrNull() as InstallException
            assertEquals(failure, error.failure)
            assertTrue(connections.isEmpty())
        }
    }

    @Test fun packageBytesMustMatchTheOfferHashAndSize() {
        for ((body, headers, failure) in listOf(
            Triple(payload.copyOf().also { it[0] = 0 }, payloadHeaders(), InstallFailure.CRX_SIGNATURE_REJECTED),
            Triple(payload, payloadHeaders(payload.size + 1), InstallFailure.STORE_UNAVAILABLE),
            Triple(payload.copyOf(payload.size - 1), payloadHeaders(), InstallFailure.CRX_SIGNATURE_REJECTED),
            Triple(payload + byteArrayOf(1), payloadHeaders(), InstallFailure.STORE_UNAVAILABLE),
        )) {
            val connections = mutableListOf<FakeConnection>()
            val error = runCatching {
                ChromeWebStore.openOffer(
                    offer(),
                    "1.0",
                    downloadFactory(connections, body, headers),
                ).use { it.readBytes() }
            }.exceptionOrNull() as InstallException
            assertEquals(failure, error.failure)
        }
    }

    @Test fun nonOfficialOrAmbiguousPackageUrlsAreRejected() {
        for (url in listOf(
            "https://example.org/crx/blobs/abc123/package_1.crx",
            packageUrl.replace("https://", "http://"),
            "$packageUrl?redirect=1",
            "$packageUrl#fragment",
            "https://clients2.googleusercontent.com/crx/blobs/abc123/package_1.zip",
            "https://clients2.googleusercontent.com@example.org/crx/blobs/abc123/package_1.crx",
            "https://clients2.googleusercontent.com:443/crx/blobs/abc123/package_1.crx",
        )) {
            val error = runCatching { offer(url = url) }.exceptionOrNull() as InstallException
            assertEquals(InstallFailure.STORE_UNAVAILABLE, error.failure)
        }
        for ((hash, size, version) in listOf(
            Triple(payloadHash.uppercase(), payload.size.toString(), "2.0"),
            Triple(payloadHash.dropLast(1), payload.size.toString(), "2.0"),
            Triple(payloadHash, "12", "2.0"),
            Triple(payloadHash, (32L * 1024 * 1024 + 1).toString(), "2.0"),
            Triple(payloadHash, payload.size.toString(), "01.0"),
        )) {
            val error = runCatching {
                ChromeWebStore.requireOffer(packageUrl, hash, size, version)
            }.exceptionOrNull() as InstallException
            assertEquals(InstallFailure.STORE_UNAVAILABLE, error.failure)
        }
    }

    @Test fun redirectAndContentEncodingFailClosed() {
        val redirected = mutableListOf<FakeConnection>()
        val redirectError = runCatching {
            ChromeWebStore.openOffer(offer(), "1.0", downloadFactory(redirected, code = 302))
        }.exceptionOrNull() as InstallException
        assertEquals(InstallFailure.STORE_UNAVAILABLE, redirectError.failure)

        val encoded = mutableListOf<FakeConnection>()
        val encodedError = runCatching {
            ChromeWebStore.openOffer(
                offer(),
                "1.0",
                downloadFactory(encoded, contentEncoding = "gzip"),
            ).use { it.readBytes() }
        }.exceptionOrNull() as InstallException
        assertEquals(InstallFailure.STORE_UNAVAILABLE, encodedError.failure)
    }

    private fun downloadFactory(
        connections: MutableList<FakeConnection>,
        body: ByteArray = payload,
        headers: Map<String, String> = payloadHeaders(),
        contentEncoding: String? = null,
        code: Int = 200,
    ): (URL) -> HttpsURLConnection = { url ->
        FakeConnection(
            url,
            code,
            body,
            headers = headers,
            contentEncoding = contentEncoding,
        ).also { connections += it }
    }

    private fun payloadHeaders(size: Int = payload.size): Map<String, String> =
        mapOf("Content-Length" to size.toString())

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }

    private class FakeConnection(
        val url: URL,
        private val code: Int,
        private val body: ByteArray,
        private val headers: Map<String, String> = emptyMap(),
        private val contentEncoding: String? = null,
    ) : HttpsURLConnection(url) {
        var disconnected = false

        override fun connect() = Unit

        override fun disconnect() {
            disconnected = true
        }

        override fun usingProxy(): Boolean = false

        override fun getResponseCode(): Int = code

        override fun getInputStream(): InputStream = body.inputStream()

        override fun getHeaderField(name: String?): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        override fun getContentEncoding(): String? = contentEncoding

        override fun getCipherSuite(): String = "TLS_NULL_WITH_NULL_NULL"

        override fun getLocalCertificates(): Array<Certificate>? = null

        override fun getServerCertificates(): Array<Certificate>? = null
    }
}
