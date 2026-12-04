package dev.cem.runtime.pages.android

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ClientCertRequest
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import dev.cem.runtime.pages.ExtensionPageClaimResult
import dev.cem.runtime.pages.ExtensionPageFailureReason
import dev.cem.runtime.pages.ExtensionPageHandle
import dev.cem.runtime.pages.ExtensionPageHost
import dev.cem.runtime.pages.ExtensionPageLoadResult
import dev.cem.runtime.pages.ExtensionPageManager
import dev.cem.runtime.pages.ExtensionPageObserver
import dev.cem.runtime.pages.ExtensionPagePresentation
import dev.cem.runtime.pages.ExtensionPageSecurityPolicy
import dev.cem.runtime.pages.ExtensionPageSessionInfo
import dev.cem.runtime.pages.ExtensionPageWebViewSettings
import java.io.ByteArrayInputStream

/**
 * Isolated host for one extension popup or options page.
 *
 * The Activity is not exported and accepts only a one-time, host-generated
 * claim token. Extension id, page kind and page path are never read from the
 * Intent. It loads no ordinary web page, exposes no JavaScript interface or
 * WebMessage listener, blocks every network destination, and tears the WebView
 * down with the page session.
 *
 * The host manager must already be installed in this process through
 * [ExtensionPageHost.install] by the trusted manager layer. Without it the
 * Activity fails closed; it never opens the installation store itself.
 */
class ExtensionPageActivity : Activity() {
    private var manager: ExtensionPageManager? = null
    private var handle: ExtensionPageHandle? = null
    private var info: ExtensionPageSessionInfo? = null
    private lateinit var progress: ProgressBar
    private var webView: WebView? = null
    private var fatalShown = false
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Set by the manager callback thread as soon as a session is revoked. */
    @Volatile
    private var revoked = false

    /** Main-thread guard so concurrent revocation paths tear down exactly once. */
    private var revocationHandled = false

    private val sessionObserver = ExtensionPageObserver { reason ->
        revoked = true
        // The manager may invoke this while holding its monitor and from a
        // WebView background thread. Never call back into the manager here.
        mainHandler.post {
            handleRevoked(reason, "extension page session was revoked")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Predictive back does not call onBackPressed on API 33+.
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) { navigateBack() }
        }
        // Never restore a page across process death: the one-time token and its
        // generation-bound session are intentionally not persisted.
        if (savedInstanceState != null) {
            showFatal(ExtensionPageFailureReason.SESSION_EXPIRED, "page session was not restored")
            return
        }

        val token = intent?.getStringExtra(EXTRA_TOKEN).orEmpty()
        intent?.removeExtra(EXTRA_TOKEN)
        val manager = ExtensionPageHost.manager()
        if (manager == null) {
            showFatal(ExtensionPageFailureReason.HOST_NOT_CONFIGURED, "extension page host is not installed")
            return
        }
        val claim = manager.claim(token)
        if (claim is ExtensionPageClaimResult.Rejected) {
            showFatal(claim.reason, claim.detail)
            return
        }
        claim as ExtensionPageClaimResult.Claimed
        this.manager = manager
        handle = claim.handle
        info = claim.info
        if (!manager.observe(claim.handle, sessionObserver)) {
            // The session disappeared between claim and observer registration.
            this.manager = null
            handle = null
            showFatal(ExtensionPageFailureReason.INVALID_SESSION, "page session ended before the host attached")
            return
        }

        if (!prepareProcessDataDirectory()) {
            this.manager?.close(claim.handle)
            handle = null
            showFatal(
                ExtensionPageFailureReason.PROCESS_ISOLATION_FAILED,
                "a dedicated WebView data directory could not be established",
            )
            return
        }
        WebView.setWebContentsDebuggingEnabled(ExtensionPageSecurityPolicy.webViewSettings.webContentsDebuggingEnabled)
        if (!blockServiceWorkers()) {
            this.manager?.close(claim.handle)
            handle = null
            showFatal(
                ExtensionPageFailureReason.WEBVIEW_UNAVAILABLE,
                "service worker requests could not be blocked",
            )
            return
        }

        val page = createPageView(claim.info)
        setContentView(page)
        if (claim.info.presentation == ExtensionPagePresentation.DIALOG) {
            applyDialogWindow()
        }
        // A revocation may have raced observer registration. The posted
        // teardown will replace this view; never start the page in the meantime.
        if (revoked) {
            destroyWebView()
            return
        }
        load(claim.info.startUrl)
    }

    override fun onPause() {
        webView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        val activeManager = manager
        val sessionHandle = handle
        if (activeManager != null && sessionHandle != null) {
            // Defence in depth for disable/update/uninstall paths that did not
            // call revokeExtension: never keep a page alive across a resume when
            // its installation generation can no longer be proven.
            val reason = activeManager.validate(sessionHandle)
            if (reason != null) {
                handleRevoked(reason, "extension page session is no longer valid")
                if (handle === sessionHandle) {
                    activeManager.close(sessionHandle)
                }
                return
            }
        }
        webView?.onResume()
    }

    @Suppress("GestureBackNavigation")
    @Deprecated("API 33+ uses OnBackInvokedDispatcher; this is the API 28-32 fallback")
    override fun onBackPressed() = navigateBack()

    private fun navigateBack() {
        val view = webView
        if (view != null && view.canGoBack()) {
            view.goBack()
        } else {
            finish()
        }
    }

    override fun onDestroy() {
        handle?.let { manager?.close(it) }
        handle = null
        manager = null
        destroyWebView()
        super.onDestroy()
    }

    /**
     * Immediately detaches and destroys the WebView. Already-loaded page
     * JavaScript must not survive a revoked session, even though resource loads
     * are also blocked by the manager.
     */
    private fun destroyWebView() {
        val view = webView ?: return
        webView = null
        (view.parent as? ViewGroup)?.removeView(view)
        view.stopLoading()
        view.clearHistory()
        view.clearCache(true)
        view.webChromeClient = null
        view.webViewClient = WebViewClient()
        view.destroy()
    }

    /** Main-thread forced teardown; safe to call from every revocation path. */
    private fun handleRevoked(reason: ExtensionPageFailureReason, detail: String) {
        if (revocationHandled || isFinishing || isDestroyed) return
        revocationHandled = true
        revoked = true
        destroyWebView()
        showFatal(reason, detail)
    }

    private fun createPageView(session: ExtensionPageSessionInfo): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
            setBackgroundColor(Color.rgb(0xF2, 0xF2, 0xF2))
        }
        val title = TextView(this).apply {
            text = "${session.displayName} · ${session.kind.wireName}"
            textSize = 16f
            setTextColor(Color.BLACK)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val close = Button(this).apply {
            text = "×"
            contentDescription = "Close"
            setOnClickListener { finish() }
        }
        header.addView(
            title,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            visibility = View.VISIBLE
        }
        val view = WebView(this)
        webView = view
        view.webChromeClient = PageChromeClient()
        view.webViewClient = PageClient()
        applySettings(view.settings, ExtensionPageSecurityPolicy.settingsForPage(session.javaScriptEnabled))

        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))
        root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun applySettings(settings: WebSettings, policy: ExtensionPageWebViewSettings) {
        settings.javaScriptEnabled = policy.javaScriptEnabled
        settings.domStorageEnabled = policy.domStorageEnabled
        settings.databaseEnabled = policy.databaseEnabled
        settings.allowFileAccess = policy.allowFileAccess
        settings.allowContentAccess = policy.allowContentAccess
        settings.allowFileAccessFromFileURLs = policy.allowFileAccessFromFileURLs
        settings.allowUniversalAccessFromFileURLs = policy.allowUniversalAccessFromFileURLs
        settings.javaScriptCanOpenWindowsAutomatically = policy.javaScriptCanOpenWindowsAutomatically
        settings.setSupportMultipleWindows(policy.supportMultipleWindows)
        settings.setSupportZoom(policy.supportZoom)
        settings.builtInZoomControls = policy.builtInZoomControls
        settings.displayZoomControls = policy.displayZoomControls
        settings.setGeolocationEnabled(policy.geolocationEnabled)
        settings.mediaPlaybackRequiresUserGesture = policy.mediaPlaybackRequiresUserGesture
        settings.mixedContentMode = if (policy.mixedContentNeverAllow) {
            WebSettings.MIXED_CONTENT_NEVER_ALLOW
        } else {
            WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        settings.cacheMode = if (policy.cacheModeNoCache) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
        settings.blockNetworkLoads = policy.blockNetworkLoads
        settings.safeBrowsingEnabled = policy.safeBrowsingEnabled
        settings.saveFormData = policy.saveFormData
        settings.loadsImagesAutomatically = true
        settings.defaultTextEncodingName = "utf-8"
        // No addJavascriptInterface, addWebMessageListener, file chooser or
        // JavaScript window creation is configured anywhere in this host.
    }

    private fun load(startUrl: String) {
        if (revoked) return
        val view = webView ?: return
        view.loadUrl(startUrl)
    }

    private fun applyDialogWindow() {
        val metrics = resources.displayMetrics
        val density = metrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val width = minOf(metrics.widthPixels - dp(32), dp(420)).coerceAtLeast(dp(240))
        val height = minOf(metrics.heightPixels - dp(48), dp(640)).coerceAtLeast(dp(320))
        window.setGravity(Gravity.CENTER)
        window.setLayout(width, height)
    }

    private fun showFatal(reason: ExtensionPageFailureReason, detail: String) {
        if (fatalShown) return
        fatalShown = true
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(Color.WHITE)
        }
        root.addView(TextView(this).apply {
            text = "Extension page unavailable"
            textSize = 18f
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "${reason.wireName}: $detail"
            textSize = 13f
            setTextColor(Color.DKGRAY)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
        })
        root.addView(Button(this).apply {
            text = "Close"
            setOnClickListener { finish() }
        })
        setContentView(root)
        setResult(RESULT_CANCELED)
    }

    private inner class PageClient : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val activeManager = manager ?: return blockedResponse(503, "HostUnavailable")
            val sessionHandle = handle ?: return blockedResponse(403, "InvalidSession")
            if (request.method != "GET") return blockedResponse(405, "MethodNotAllowed")
            val url = request.url?.toString().orEmpty()
            return when (val result = activeManager.load(sessionHandle, url)) {
                is ExtensionPageLoadResult.Loaded -> loadedResponse(result)
                is ExtensionPageLoadResult.Rejected -> blockedResponse(result.statusCode, result.reason.wireName)
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val activeManager = manager ?: return true
            val sessionHandle = handle ?: return true
            val decision = activeManager.navigationAllowed(sessionHandle, request.url?.toString().orEmpty())
            // Returning true cancels the navigation. The request is never handed
            // to an external browser, custom tab or ordinary page host.
            return !decision.allowed
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (request.isForMainFrame) {
                val activeManager = manager
                val sessionHandle = handle
                handleRevoked(
                    ExtensionPageFailureReason.WEBVIEW_UNAVAILABLE,
                    "main document could not be loaded",
                )
                if (activeManager != null && sessionHandle != null) {
                    activeManager.close(sessionHandle)
                }
            }
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
        }

        override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) {
            request.cancel()
        }

        override fun onReceivedHttpAuthRequest(
            view: WebView,
            handler: HttpAuthHandler,
            host: String,
            realm: String,
        ) {
            handler.cancel()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            // The renderer is already dead. Detach and destroy the WebView
            // immediately, then close the session; returning true tells the
            // platform this host handled the crash.
            val activeManager = manager
            val sessionHandle = handle
            handleRevoked(
                ExtensionPageFailureReason.WEBVIEW_UNAVAILABLE,
                "page renderer exited",
            )
            if (activeManager != null && sessionHandle != null) {
                activeManager.close(sessionHandle)
            }
            return true
        }
    }

    private inner class PageChromeClient : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            if (::progress.isInitialized) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            // The result message is not consumed: the WebView must not create a
            // second, unmanaged window.
            return false
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            request.deny()
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String,
            callback: GeolocationPermissions.Callback,
        ) {
            callback.invoke(origin, false, false)
        }

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean {
            filePathCallback.onReceiveValue(null)
            return true
        }
    }

    private fun loadedResponse(result: ExtensionPageLoadResult.Loaded): WebResourceResponse {
        val headers = LinkedHashMap(result.headers)
        headers["Content-Length"] = result.bytes.size.toString()
        return WebResourceResponse(
            result.mime,
            ExtensionPageSecurityPolicy.charsetFor(result.mime),
            200,
            "OK",
            headers,
            ByteArrayInputStream(result.bytes),
        )
    }

    private fun blockedResponse(statusCode: Int, reason: String): WebResourceResponse {
        val headers = LinkedHashMap(ExtensionPageSecurityPolicy.responseHeaders())
        headers["Content-Length"] = "0"
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            statusCode,
            reason,
            headers,
            ByteArrayInputStream(ByteArray(0)),
        )
    }

    private fun prepareProcessDataDirectory(): Boolean = synchronized(ProcessState.lock) {
        if (ProcessState.dataDirectoryPrepared) return true
        return try {
            WebView.setDataDirectorySuffix(DATA_DIRECTORY_SUFFIX)
            ProcessState.dataDirectoryPrepared = true
            true
        } catch (_: IllegalStateException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }
    }

    private fun blockServiceWorkers(): Boolean = synchronized(ProcessState.lock) {
        if (ProcessState.serviceWorkersBlocked) return true
        return try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(
                object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse =
                        blockedResponse(403, "ServiceWorkerBlocked")
                },
            )
            ProcessState.serviceWorkersBlocked = true
            true
        } catch (_: IllegalStateException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }
    }

    private object ProcessState {
        val lock = Any()
        var dataDirectoryPrepared = false
        var serviceWorkersBlocked = false
    }

    companion object {
        private const val EXTRA_TOKEN = "dev.cem.runtime.pages.TOKEN"
        private const val DATA_DIRECTORY_SUFFIX = "cem-extension-pages-v1"

        /**
         * The only supported launch path. Callers pass the opaque token from
         * [dev.cem.runtime.pages.ExtensionPageLaunch] and no other page data.
         */
        fun createIntent(context: Context, token: String): Intent =
            Intent(context, ExtensionPageActivity::class.java)
                .putExtra(EXTRA_TOKEN, token)
    }
}
