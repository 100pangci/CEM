package dev.cem.runtime.resource

import dev.cem.contract.DocumentKey
import dev.cem.contract.ExecutionScope
import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallPaths
import dev.cem.runtime.manifest.MatchPattern
import java.io.IOException
import java.net.URI

/** Logical extension resources only. This does not register or emulate a browser origin. */
internal class ResourceManager(
    private val catalog: (ProfileKey, String) -> Snapshot?,
    private val liveExtension: (ExecutionScope) -> Boolean,
    private val liveWebDocument: (WebDocument) -> Boolean,
) {
    internal sealed interface Requester {
        val profile: ProfileKey
        data class Extension(val scope: ExecutionScope) : Requester { override val profile get() = scope.profile }
        /** [origin] is a committed principal supplied by the host, not Referer or a claimed URL. */
        data class Web(val document: WebDocument) : Requester { override val profile get() = document.profile }
    }

    internal data class WebDocument(val profile: ProfileKey, val key: DocumentKey, val origin: URI)

    internal data class PublicRule(val resource: ResourceGlob, val origins: List<MatchPattern>)

    internal class Snapshot(
        val installation: InstallationRef,
        val webAccessible: List<PublicRule>,
        val extensionPagesCsp: String?,
        /** Must use an immutable snapshot and enforce maxBytes before allocating or reading. */
        val read: (path: String, maxBytes: Int) -> ByteArray?,
    )

    internal sealed interface Result {
        data class Loaded(val mime: String, val data: ByteArray, val extensionPagesCsp: String?) : Result
        data object Denied : Result
        data object Unavailable : Result
    }

    fun load(requester: Requester, url: String): Result {
        val address = parseAddress(url) ?: return Result.Denied
        if (requester.profile.incognito) return Result.Denied
        val snapshot = catalog(requester.profile, address.id) ?: return Result.Denied
        if (snapshot.installation.installation.extensionId != address.id || !allowed(requester, snapshot, address.path)) {
            return Result.Denied
        }
        val bytes = try { snapshot.read(address.path, MAX_RESPONSE_BYTES) } catch (_: IOException) { null }
            ?: return Result.Unavailable
        if (bytes.size > MAX_RESPONSE_BYTES) return Result.Unavailable
        val current = catalog(requester.profile, address.id) ?: return Result.Denied
        if (current.installation != snapshot.installation || !allowed(requester, current, address.path)) return Result.Denied
        val csp = current.extensionPagesCsp.takeIf { requester is Requester.Extension }
        return Result.Loaded(mime(address.path), bytes, csp)
    }

    private fun allowed(requester: Requester, snapshot: Snapshot, path: String): Boolean = when (requester) {
        is Requester.Extension -> requester.scope.installation == snapshot.installation && liveExtension(requester.scope)
        is Requester.Web -> {
            val origin = requester.document.origin
            origin.scheme in setOf("http", "https") && origin.host != null && origin.rawUserInfo == null &&
                origin.rawPath in setOf("", "/") && origin.rawQuery == null && origin.rawFragment == null &&
                liveWebDocument(requester.document) && snapshot.webAccessible.any { rule ->
                    rule.resource.matches(path) && rule.origins.any { it.matches("${origin.scheme}://${origin.rawAuthority}/") }
                }
        }
    }

    private data class Address(val id: String, val path: String)

    private fun parseAddress(url: String): Address? {
        if (url.length !in 1..MAX_URL_CHARS) return null
        return try {
            val uri = URI(url)
            val id = uri.host ?: return null
            if (uri.scheme != "chrome-extension" || uri.rawAuthority != id || !InstallPaths.isExtensionId(id) ||
                uri.rawQuery != null || uri.rawFragment != null
            ) return null
            val raw = uri.rawPath ?: return null
            // No percent-encoded paths in the initial router: fail closed instead of decoding two
            // different ways at the Host and snapshot layers (notably encoded '/' and '..').
            if (!raw.startsWith('/') || '%' in raw) return null
            Address(id, InstallPaths.normalizeFilePath(raw.substring(1), limits))
        } catch (_: java.net.URISyntaxException) {
            null
        } catch (_: InstallException) {
            null
        }
    }

    /** Chromium WAR resource patterns use `*`; nothing is interpreted as a regular expression. */
    internal class ResourceGlob(private val pattern: String) {
        init {
            require(pattern.length in 1..256 && !pattern.startsWith('/') && '%' !in pattern)
            require(pattern.none { it.isWhitespace() || it.isISOControl() || it in "\\:?#" })
            require(pattern.split('/').none { it in setOf("", ".", "..") })
        }

        fun matches(path: String): Boolean {
            var position = 0
            var token = 0
            var star = -1
            var start = 0
            while (position < path.length) {
                if (token < pattern.length && pattern[token] != '*' && pattern[token] == path[position]) {
                    token++
                    position++
                } else if (token < pattern.length && pattern[token] == '*') {
                    star = token++
                    start = position
                } else if (star >= 0) {
                    token = star + 1
                    position = ++start
                } else return false
            }
            while (token < pattern.length && pattern[token] == '*') token++
            return token == pattern.length
        }
    }

    private companion object {
        const val MAX_URL_CHARS = 8_192
        const val MAX_RESPONSE_BYTES = 256 * 1024
        val limits = InstallLimits()

        fun mime(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "css" -> "text/css"
            "html", "htm" -> "text/html"
            "js", "mjs" -> "text/javascript"
            "json" -> "application/json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "svg" -> "image/svg+xml"
            "webp" -> "image/webp"
            "woff2" -> "font/woff2"
            "woff" -> "font/woff"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
    }
}
