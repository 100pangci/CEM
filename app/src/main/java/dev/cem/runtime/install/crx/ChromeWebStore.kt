package dev.cem.runtime.install.crx

import android.util.Xml
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallPaths
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/** Public update2 GET subset. No browser account, cookies, telemetry, or Chrome client impersonation. */
internal object ChromeWebStore {
    private const val UPDATE = "https://clients2.google.com/service/update2/crx"
    private const val STORE = "chromewebstore.google.com"
    private const val DOWNLOAD = "clients2.googleusercontent.com"
    private const val NAMESPACE = "http://www.google.com/update2/response"
    private const val XML_LIMIT = 64 * 1024
    private val detail = Regex("/detail/(?:[A-Za-z0-9_%.-]{1,256}/)?([a-p]{32})/?")
    private val version = Regex("(?:0|[1-9][0-9]{0,4})(?:\\.(?:0|[1-9][0-9]{0,4})){0,3}")
    private val sha256 = Regex("[a-f0-9]{64}")
    private val packagePath = Regex("/crx/blobs/[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+\\.crx")

    fun parseReference(reference: String): String {
        val text = reference.trim()
        if (InstallPaths.isExtensionId(text)) return text
        return detailPageId(text)
            ?: throw InstallException(InstallFailure.INVALID_ARGUMENT, "not an official store detail link or extension id")
    }

    fun detailPageId(url: String): String? {
        if (url.length !in 1..1024) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (!isHttps(uri, STORE)) return null
        return detail.matchEntire(uri.rawPath)?.groupValues?.get(1)
    }

    fun openPackage(
        extensionId: String,
        installedVersion: String? = null,
        chromeVersion: String? = null,
        connection: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    ): InputStream {
        val id = InstallPaths.requireExtensionId(extensionId)
        val current = installedVersion ?: "0"
        if (!version.matches(current)) throw unavailable()
        val query = URLEncoder.encode("id=$id&v=$current&installsource=ondemand&uc", "UTF-8")
        // Request an offer compatible with the actual installed browser. The request remains an
        // Android extension update client: no Chrome UA, prod/brand/channel or login credentials.
        val compatibility = chromeVersion?.takeIf(version::matches)?.let { "&prodversion=$it" }.orEmpty()
        val offer = storeNetwork {
            val metadata = connect(URI("$UPDATE?os=android&acceptformat=crx3$compatibility&x=$query"), "application/xml,text/xml", connection)
            try {
                if (metadata.responseCode != 200) throw unavailable()
                metadata.inputStream.use { parseOffer(it.readBounded(XML_LIMIT), id) }
            } finally {
                metadata.disconnect()
            }
        }
        return openOffer(offer, installedVersion, connection)
    }

    /**
     * Completes a validated offer after the version comparison. Kept separate
     * from XML parsing so the download, monotonic-version and integrity rules
     * can be exercised on a plain JVM; official update2 XML parsing is covered
     * by the device smoke test.
     */
    internal fun openOffer(
        offer: Offer,
        installedVersion: String?,
        connection: (URL) -> HttpsURLConnection,
    ): InputStream {
        val current = installedVersion ?: "0"
        if (!version.matches(current) || !version.matches(offer.version) ||
            !sha256.matches(offer.sha256) ||
            offer.size !in 13..InstallLimits().maxArchiveBytes ||
            !isHttps(offer.url, DOWNLOAD) || offer.url.rawQuery != null || offer.url.rawFragment != null ||
            !packagePath.matches(offer.url.rawPath) || offer.url.rawPath.length > 2048
        ) throw unavailable()
        if (installedVersion != null) {
            val compare = compareVersions(offer.version, installedVersion)
            if (compare == 0) throw noUpdate()
            if (compare < 0) throw unavailable()
        }
        return storeNetwork {
            val download = connect(offer.url, "application/x-chrome-extension,application/octet-stream", connection)
            try {
                if (download.responseCode != 200) throw unavailable()
                val length = download.getHeaderField("Content-Length")
                if (length != null && length.toLongOrNull() != offer.size) throw unavailable()
                val encoding = download.contentEncoding
                if (encoding != null && !encoding.equals("identity", ignoreCase = true)) throw unavailable()
                VerifiedDownload(download, download.inputStream, offer)
            } catch (error: Exception) {
                download.disconnect()
                throw error
            }
        }
    }

    private fun isHttps(uri: URI, host: String): Boolean = uri.scheme.equals("https", ignoreCase = true) &&
        uri.rawAuthority.equals(host, ignoreCase = true) && uri.host.equals(host, ignoreCase = true)

    private fun connect(uri: URI, accept: String, connection: (URL) -> HttpsURLConnection) = connection(uri.toURL()).apply {
        instanceFollowRedirects = false
        connectTimeout = 10_000
        readTimeout = 10_000
        useCaches = false
        setRequestProperty("User-Agent", "extension-update-client/1")
        setRequestProperty("Accept", accept)
        setRequestProperty("Accept-Encoding", "identity")
    }

    internal data class Offer(val url: URI, val sha256: String, val size: Long, val version: String)

    /**
     * Validates the untrusted updatecheck attributes that select a package.
     * Exposed for plain-JVM tests; the XML shape itself is covered by the
     * device smoke test.
     */
    internal fun requireOffer(
        codebase: String?,
        hash: String?,
        size: String?,
        versionText: String?,
    ): Offer = try {
        val url = URI(codebase ?: throw unavailable())
        val digest = hash?.takeIf(sha256::matches) ?: throw unavailable()
        val bytes = size?.toLongOrNull()?.takeIf { it in 13..InstallLimits().maxArchiveBytes }
            ?: throw unavailable()
        val release = versionText?.takeIf(version::matches) ?: throw unavailable()
        if (!isHttps(url, DOWNLOAD) || url.rawQuery != null || url.rawFragment != null ||
            !packagePath.matches(url.rawPath) || url.rawPath.length > 2048
        ) throw unavailable()
        Offer(url, digest, bytes, release)
    } catch (_: java.net.URISyntaxException) {
        throw unavailable()
    }

    private fun parseOffer(body: ByteArray, id: String): Offer {
        try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(body.inputStream(), "UTF-8")
            var root = false
            var matchingApp = false
            var checkFound = false
            var result: Offer? = null
            while (true) {
                when (parser.nextToken()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.DOCDECL, XmlPullParser.ENTITY_REF -> throw unavailable()
                    XmlPullParser.START_TAG -> {
                        if (parser.depth > 4 || parser.attributeCount > 32) throw unavailable()
                        if (parser.namespace != NAMESPACE) throw unavailable()
                        fun attribute(name: String) = parser.getAttributeValue(null, name)
                        when {
                            parser.depth == 1 -> {
                                if (root || parser.name != "gupdate" || attribute("protocol") != "2.0") throw unavailable()
                                root = true
                            }
                            parser.depth == 2 && parser.name == "app" -> {
                                if (matchingApp || attribute("appid") != id || attribute("status") != "ok") throw unavailable()
                                matchingApp = true
                            }
                            parser.depth == 3 && parser.name == "updatecheck" && matchingApp -> {
                                if (checkFound) throw unavailable()
                                checkFound = true
                                val status = attribute("status")
                                if (status == "noupdate" || status == "no_update") continue
                                if (status != "ok") throw unavailable()
                                result = requireOffer(
                                    attribute("codebase"),
                                    attribute("hash_sha256"),
                                    attribute("size"),
                                    attribute("version"),
                                )
                            }
                            parser.depth == 2 && parser.name == "daystart" -> Unit
                            else -> throw unavailable()
                        }
                    }
                }
            }
            if (!root || !matchingApp || !checkFound) throw unavailable()
            return result ?: throw noUpdate()
        } catch (_: XmlPullParserException) {
            throw unavailable()
        } catch (_: java.net.URISyntaxException) {
            throw unavailable()
        }
    }

    private fun compareVersions(left: String, right: String): Int {
        val a = left.split('.')
        val b = right.split('.')
        for (i in 0..3) {
            val comparison = (a.getOrNull(i)?.toInt() ?: 0).compareTo(b.getOrNull(i)?.toInt() ?: 0)
            if (comparison != 0) return comparison
        }
        return 0
    }

    private class VerifiedDownload(
        private val connection: HttpsURLConnection,
        input: InputStream,
        private val offer: Offer,
    ) : FilterInputStream(input) {
        private val digest = MessageDigest.getInstance("SHA-256")
        private var readBytes = 0L
        private var finished = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (finished) return -1
            val n = storeNetwork { super.read(buffer, offset, length) }
            if (n < 0) {
                if (readBytes != offer.size || digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } != offer.sha256) {
                    throw InstallException(InstallFailure.CRX_SIGNATURE_REJECTED, "download does not match store package metadata")
                }
                finished = true
            } else {
                readBytes += n
                if (readBytes > offer.size) throw unavailable()
                digest.update(buffer, offset, n)
            }
            return n
        }

        override fun close() {
            try { storeNetwork { super.close() } } finally { connection.disconnect() }
        }
    }

    private fun InputStream.readBounded(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val n = read(buffer)
            if (n < 0) return out.toByteArray()
            if (n == 0 || n > limit - out.size()) throw unavailable()
            out.write(buffer, 0, n)
        }
    }

    private fun unavailable() = InstallException(InstallFailure.STORE_UNAVAILABLE, "official distribution unavailable")
    private fun noUpdate() = InstallException(InstallFailure.STORE_NO_UPDATE, "no new release offered by the store")
}

/** Classify only official HTTP I/O; do not turn descriptor, signature or local storage errors into network errors. */
internal inline fun <T> storeNetwork(request: () -> T): T = try {
    request()
} catch (error: IOException) {
    val failure = when (error) {
        is InstallException -> throw error
        is UnknownHostException -> InstallFailure.STORE_DNS
        is SocketTimeoutException -> InstallFailure.STORE_TIMEOUT
        is SSLException -> InstallFailure.STORE_TLS
        is InterruptedIOException -> throw error
        else -> InstallFailure.STORE_NETWORK
    }
    throw InstallException(failure, "official store network request failed", error)
}
