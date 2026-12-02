package dev.cem.runtime.pages

/**
 * Host-controlled WebView policy for extension pages.
 *
 * These are pure values so JVM tests can assert the security posture without
 * instantiating Android WebView. The Activity applies exactly this snapshot and
 * adds no JavaScript interface, WebMessage listener or downloadable file path.
 */
internal data class ExtensionPageWebViewSettings(
    val javaScriptEnabled: Boolean = true,
    val domStorageEnabled: Boolean = false,
    val databaseEnabled: Boolean = false,
    val allowFileAccess: Boolean = false,
    val allowContentAccess: Boolean = false,
    val allowFileAccessFromFileURLs: Boolean = false,
    val allowUniversalAccessFromFileURLs: Boolean = false,
    val javaScriptCanOpenWindowsAutomatically: Boolean = false,
    val supportMultipleWindows: Boolean = false,
    val supportZoom: Boolean = false,
    val builtInZoomControls: Boolean = false,
    val displayZoomControls: Boolean = false,
    val geolocationEnabled: Boolean = false,
    val mediaPlaybackRequiresUserGesture: Boolean = true,
    val mixedContentNeverAllow: Boolean = true,
    val cacheModeNoCache: Boolean = true,
    /** Requested from Android; the coordinator verified intercepted fixtures still load. */
    val blockNetworkLoads: Boolean = true,
    val safeBrowsingEnabled: Boolean = true,
    val saveFormData: Boolean = false,
    val webContentsDebuggingEnabled: Boolean = false,
    /** There is deliberately no per-view cookie toggle here; global CookieManager is not touched. */
    val javascriptInterfaces: Int = 0,
) {
    init {
        require(javascriptInterfaces == 0) { "extension pages must not expose a JavaScript interface" }
        require(!allowFileAccess && !allowContentAccess) { "file and content access must stay disabled" }
        require(!allowFileAccessFromFileURLs && !allowUniversalAccessFromFileURLs) {
            "file URL origin access must stay disabled"
        }
        require(!javaScriptCanOpenWindowsAutomatically && !supportMultipleWindows) {
            "extension pages must not open new windows"
        }
        require(blockNetworkLoads) { "network loads must be blocked" }
        require(!domStorageEnabled && !databaseEnabled) { "persistent page storage must stay disabled" }
        require(mixedContentNeverAllow) { "mixed content must stay disabled" }
        require(cacheModeNoCache) { "page responses must not be cached" }
        require(!geolocationEnabled) { "geolocation must stay disabled" }
    }
}

internal object ExtensionPageSecurityPolicy {
    /**
     * Fixed baseline. A manifest `content_security_policy.extension_pages` is
     * intentionally not merged here: manifest CSP is an extension-supplied
     * policy, and this first slice fails closed with one host-owned policy.
     */
    const val CONTENT_SECURITY_POLICY =
        "default-src 'none'; " +
            "script-src 'self'; " +
            "style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data:; " +
            "font-src 'self'; " +
            "media-src 'self'; " +
            "connect-src 'none'; " +
            "object-src 'none'; " +
            "frame-src 'none'; " +
            "child-src 'none'; " +
            "worker-src 'none'; " +
            "manifest-src 'none'; " +
            "form-action 'none'; " +
            "base-uri 'none'; " +
            "frame-ancestors 'none'"

    val webViewSettings = ExtensionPageWebViewSettings()

    fun responseHeaders(): Map<String, String> = linkedMapOf(
        "Content-Security-Policy" to CONTENT_SECURITY_POLICY,
        "X-Content-Type-Options" to "nosniff",
        "Referrer-Policy" to "no-referrer",
        "Cache-Control" to "no-store",
        "Cross-Origin-Opener-Policy" to "same-origin",
        "Cross-Origin-Resource-Policy" to "same-origin",
        "X-Frame-Options" to "DENY",
        "Permissions-Policy" to "camera=(), microphone=(), geolocation=()",
    )

    fun mimeFor(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html"
        "css" -> "text/css"
        "js", "mjs" -> "text/javascript"
        "json", "map" -> "application/json"
        "xml" -> "application/xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "svg" -> "image/svg+xml"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "ico" -> "image/x-icon"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "eot" -> "application/vnd.ms-fontobject"
        "txt" -> "text/plain"
        "mp3" -> "audio/mpeg"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "wasm" -> "application/wasm"
        else -> "application/octet-stream"
    }

    /** Charset is only supplied for textual package resources. */
    fun charsetFor(mime: String): String? = when {
        mime.startsWith("text/") -> "utf-8"
        mime == "application/json" || mime == "application/xml" || mime == "image/svg+xml" -> "utf-8"
        else -> null
    }
}
