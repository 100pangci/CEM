package dev.cem.host

import dev.cem.host.discovery.HostAnchorProfile
import dev.cem.host.discovery.TabDestroyShape
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * ABI from the signed Play ARM64 APK set, not Chromium's unoptimized Java source. The supplied
 * profile is selected for one exact build/signature by the host adapter resolver; this class only
 * proves that each pinned anchor still has the audited descriptor.
 */
internal class Chrome158Bindings(
    private val loader: ClassLoader,
    profile: HostAnchorProfile,
) {
    private fun cls(name: String): Class<*> = Class.forName(name, false, loader)
    private val tab = cls("org.chromium.chrome.browser.tab.TabImpl")
    private val profileClass = cls("org.chromium.chrome.browser.profiles.Profile")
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
    val tabDestroy: Method = when (profile.tabDestroy) {
        TabDestroyShape.INT_BOOL_TO_BOOL -> tab.method(
            "destroyInternal",
            Boolean::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        )
        TabDestroyShape.BOOL_TO_INT -> tab.method(
            "destroyInternal",
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        )
    }
    val tabDestroyed = tab.method("isDestroyed", Boolean::class.javaPrimitiveType!!)
    val tabId = tab.method("getId", Int::class.javaPrimitiveType!!)
    val tabContents = tab.method("getWebContents", contents)
    val tabProfile = tab.method("getProfile", profileClass)
    val tabPrivate = tab.method("isIncognito", Boolean::class.javaPrimitiveType!!)
    val profilePrivate = profileClass.method("isOffTheRecord", Boolean::class.javaPrimitiveType!!)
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
    val elementAvailable = observer.method("primaryMainDocumentElementAvailable", Void.TYPE)
    val finishLoad = observer.method(
        "didFinishLoadInPrimaryMainFrame", Void.TYPE, page, Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!, url, Boolean::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
    )
    val destroyContents = observer.method("webContentsDestroyed", Void.TYPE)
    val gone = observer.method("primaryMainFrameRenderProcessGone", Void.TYPE, Int::class.javaPrimitiveType!!)
    val frameCreate = observer.method("renderFrameCreated", Void.TYPE, *Array(2) { Int::class.javaPrimitiveType!! })
    val frameDelete = observer.method("renderFrameDeleted", Void.TYPE, *Array(2) { Int::class.javaPrimitiveType!! })

    private val hostId = cls(profile.hostIdClass)
    private val frameId = frame.method("getGlobalRenderFrameHostId", hostId)
    private val childId = hostId.getField("a").also { check(it.type === Int::class.javaPrimitiveType) }
    private val routingId = hostId.getField("b").also { check(it.type === Int::class.javaPrimitiveType) }
    fun hostId(receiver: Any): HostFrameHostId {
        val id = frameId.invoke(receiver) ?: error("missing host frame id")
        return HostFrameHostId(childId.getInt(id), routingId.getInt(id))
    }

    // These three R8 names are pinned per build. Never try similar signatures on another build.
    // e() checks for a cleared native reference and returns the RFH's committed GURL.
    val committed = impl.method("e", url)
    val descendants = frame.method("c", List::class.java)
    val framePrivate = frame.method("isIncognito", Boolean::class.javaPrimitiveType!!)
    // GURL.k() is the checked canonical spec accessor on the audited base DEX.
    private val gurlText = url.method("k", String::class.java)
    // This exact APK exposes a two-argument wrapper whose DEX hardcodes world ID 4.
    // World 4 is not reserved or private; this is not a source API or document-identity contract.
    val execute = frame.method("executeJavaScriptInIsolatedWorld", Void.TYPE, String::class.java, callback)
    val gurl = url.getConstructor(String::class.java)

    /** The frame's committed URL text, or null when the native reference is already cleared. */
    fun committedUrl(receiver: Any): String? {
        val value = committed.invoke(receiver) ?: return null
        return (gurlText.invoke(value) as? String)?.takeIf { it.length in 1..8_192 }
    }

    private fun Class<*>.method(name: String, result: Class<*>, vararg params: Class<*>): Method =
        getMethod(name, *params).also {
            check(it.returnType === result && Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers))
        }
}
