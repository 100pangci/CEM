package dev.cem.runtime.pages

import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallPaths
import java.net.URI
import java.net.URISyntaxException

/**
 * Synthetic, private page origin.
 *
 * This is not a `chrome-extension://` principal and must never be treated as
 * one. The `.invalid` namespace cannot resolve publicly; every request is
 * intercepted and served from one bounded installation snapshot, with the
 * per-extension host written by the host, not by page script.
 */
internal object ExtensionPageUrl {
    const val SYNTHETIC_SUFFIX = ".cem-extension.invalid"
    const val MAX_URL_CHARS = 8_192
    private val LIMITS = InstallLimits()

    fun startUrl(extensionId: String, path: String): String =
        "https://$extensionId$SYNTHETIC_SUFFIX/$path"

    /**
     * Parses [url] only when it belongs exactly to [extensionId]'s synthetic
     * origin. Queries and fragments are accepted but never influence the
     * resource path. Percent-encoded paths are rejected so there is exactly one
     * canonical file name at every layer.
     */
    fun parse(url: String, extensionId: String): String? {
        if (url.length !in 1..MAX_URL_CHARS) return null
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return null
        }
        if (uri.scheme != "https") return null
        if (uri.rawUserInfo != null || uri.port != -1) return null
        if (uri.rawAuthority != extensionId + SYNTHETIC_SUFFIX) return null
        val rawPath = uri.rawPath ?: return null
        if (rawPath.length !in 2..MAX_URL_CHARS || !rawPath.startsWith('/')) return null
        if (rawPath.contains('%') || rawPath.contains('\\')) return null
        if (rawPath.any { it.isISOControl() }) return null
        val path = try {
            InstallPaths.normalizeFilePath(rawPath.substring(1), LIMITS)
        } catch (_: InstallException) {
            return null
        }
        return path
    }
}
