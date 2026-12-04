package dev.cem.runtime.pages

/**
 * Host-controlled WebView policy for extension pages.
 *
 * These are pure values so JVM tests can assert the security posture without
 * instantiating Android WebView. The Activity applies exactly this snapshot and
 * adds no JavaScript interface, WebMessage listener or downloadable file path.
 */
internal data class ExtensionPageWebViewSettings(
    val javaScriptEnabled: Boolean = false,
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
     * Host-owned policy. The production static mode disables scripts; a script
     * policy is available only to explicitly scoped fixtures/experiments.
     * Manifest `extension_pages` CSP is never used to weaken this baseline.
     */
    private const val CSP_PREFIX =
        "default-src 'none'; "
    private const val CSP_SUFFIX =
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

    const val CONTENT_SECURITY_POLICY = CSP_PREFIX + "script-src 'self'; " + CSP_SUFFIX
    const val STATIC_CONTENT_SECURITY_POLICY = CSP_PREFIX + "script-src 'none'; " + CSP_SUFFIX

    val webViewSettings = ExtensionPageWebViewSettings()

    fun settingsForPage(javaScriptEnabled: Boolean): ExtensionPageWebViewSettings =
        webViewSettings.copy(javaScriptEnabled = javaScriptEnabled)

    fun responseHeaders(javaScriptEnabled: Boolean = false): Map<String, String> = linkedMapOf(
        "Content-Security-Policy" to if (javaScriptEnabled) CONTENT_SECURITY_POLICY else STATIC_CONTENT_SECURITY_POLICY,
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
