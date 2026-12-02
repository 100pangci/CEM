package dev.cem.host

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** ABI from the signed Play ARM64 APK, not Chromium's unoptimized Java source. */
internal class Chrome158Bindings(private val loader: ClassLoader) {
    private fun cls(name: String): Class<*> = Class.forName(name, false, loader)
    private val tab = cls("org.chromium.chrome.browser.tab.TabImpl")
    private val profile = cls("org.chromium.chrome.browser.profiles.Profile")
    private val contents = cls("org.chromium.content_public.browser.WebContents")
    private val observer = cls("org.chromium.content.browser.webcontents.WebContentsObserverProxy")
    private val nav = cls("org.chromium.content_public.browser.NavigationHandle")
    private val page = cls("org.chromium.content_public.browser.Page")
    private val frame = cls("org.chromium.content_public.browser.RenderFrameHost")
    private val impl = cls("org.chromium.content.browser.framehost.RenderFrameHostImpl")
    private val url = cls("org.chromium.url.GURL")
    val callback = cls("org.chromium.content_public.browser.JavaScriptCallback")
    val onResult = callback.method("a", Void.TYPE, String::class.java).also {
        check(callback.isInterface && Modifier.isAbstract(it.modifiers) && callback.methods.size == 1)
    }

    val tabShow = tab.method("show", Void.TYPE, Int::class.javaPrimitiveType!!)
    val tabDestroy = tab.method("destroyInternal", Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
    val tabDestroyed = tab.method("isDestroyed", Boolean::class.javaPrimitiveType!!)
    val tabId = tab.method("getId", Int::class.javaPrimitiveType!!)
    val tabContents = tab.method("getWebContents", contents)
    val tabProfile = tab.method("getProfile", profile)
    val tabPrivate = tab.method("isIncognito", Boolean::class.javaPrimitiveType!!)
    val profilePrivate = profile.method("isOffTheRecord", Boolean::class.javaPrimitiveType!!)
    val contentsPrivate = contents.method("isIncognito", Boolean::class.javaPrimitiveType!!)
    val contentsDestroyed = contents.method("isDestroyed", Boolean::class.javaPrimitiveType!!)
    val mainFrame = contents.method("getMainFrame", frame)
    val proxy = observer.getMethod("getFromWebContents", contents).also {
        check(it.returnType === observer && Modifier.isStatic(it.modifiers))
    }
    val title = observer.method("titleWasSet", Void.TYPE, String::class.java)
    val startNav = observer.method("didStartNavigationInPrimaryMainFrame", Void.TYPE, nav)
    val endNav = observer.method("didFinishNavigationInPrimaryMainFrame", Void.TYPE, nav)
    val primaryPage = observer.method("primaryPageChanged", Void.TYPE, page)
    val domLoaded = observer.method("documentLoadedInPrimaryMainFrame", Void.TYPE, page, *Array(3) { Int::class.javaPrimitiveType!! })
    val destroyContents = observer.method("webContentsDestroyed", Void.TYPE)
    val gone = observer.method("primaryMainFrameRenderProcessGone", Void.TYPE, Int::class.javaPrimitiveType!!)
    val frameCreate = observer.method("renderFrameCreated", Void.TYPE, *Array(2) { Int::class.javaPrimitiveType!! })
    val frameDelete = observer.method("renderFrameDeleted", Void.TYPE, *Array(2) { Int::class.javaPrimitiveType!! })

    private val hostId = cls("tsb")
    private val frameId = frame.method("getGlobalRenderFrameHostId", hostId)
    private val childId = hostId.getField("a").also { check(it.type === Int::class.javaPrimitiveType) }
    private val routingId = hostId.getField("b").also { check(it.type === Int::class.javaPrimitiveType) }
    fun hostId(receiver: Any): HostFrameHostId {
        val id = frameId.invoke(receiver) ?: error("missing host frame id")
        return HostFrameHostId(childId.getInt(id), routingId.getInt(id))
    }

    // These three R8 names are pinned to this APK. Never try similar signatures on another build.
    // e() checks for a cleared native reference and returns the RFH's committed GURL.
    val committed = impl.method("e", url)
    val descendants = frame.method("c", List::class.java)
    val framePrivate = frame.method("isIncognito", Boolean::class.javaPrimitiveType!!)
    // This exact APK exposes a two-argument wrapper whose DEX hardcodes world ID 4.
    // World 4 is not reserved or private; this is not a source API or document-identity contract.
    val execute = frame.method("executeJavaScriptInIsolatedWorld", Void.TYPE, String::class.java, callback)
    val gurl = url.getConstructor(String::class.java)

    private fun Class<*>.method(name: String, result: Class<*>, vararg params: Class<*>): Method =
        getMethod(name, *params).also {
            check(it.returnType === result && Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers))
        }

    companion object {
        private const val PACKAGE = "com.android.chrome"
        private const val VERSION = "158.0.8127.42"
        private const val VERSION_CODE = 812704204L
        private const val SIGNER = "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83"

        @Suppress("DEPRECATION")
        fun supports(app: Application): Boolean {
            if (app.packageName != PACKAGE || Build.VERSION.SDK_INT != 37 || !Process.is64Bit() ||
                Build.SUPPORTED_ABIS.firstOrNull() != "arm64-v8a"
            ) return false
            val pm = app.packageManager
            val info = pm.getPackageInfo(PACKAGE, 0)
            return info.longVersionCode == VERSION_CODE && info.versionName == VERSION &&
                pm.hasSigningCertificate(PACKAGE, SIGNER.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), PackageManager.CERT_INPUT_SHA256)
        }
    }
}
