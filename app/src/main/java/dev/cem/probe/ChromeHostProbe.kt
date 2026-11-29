package dev.cem.probe

/** Source-name presence only. No class initialization, member calls, or object acquisition. */
internal object ChromeHostProbe {
    private val candidates = mapOf(
        "web_contents" to "org.chromium.content_public.browser.WebContents",
        "render_frame_host" to "org.chromium.content_public.browser.RenderFrameHost",
        "tab" to "org.chromium.chrome.browser.tab.Tab",
        "profile" to "org.chromium.chrome.browser.profiles.Profile",
    )

    fun observe(loader: ClassLoader, report: (String, String) -> Unit) {
        candidates.forEach { (candidate, className) ->
            val result = try {
                Class.forName(className, false, loader)
                "linkable"
            } catch (_: ClassNotFoundException) {
                "not_visible"
            } catch (_: LinkageError) {
                "linkage_error"
            } catch (_: SecurityException) {
                "denied"
            }
            report(candidate, result)
        }
    }
}
