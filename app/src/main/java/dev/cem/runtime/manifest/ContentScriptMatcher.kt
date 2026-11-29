package dev.cem.runtime.manifest

/**
 * Pure URL/frame matching for validated content scripts. It does not schedule
 * or execute anything; the caller still has to provide a host-verified document
 * and the requested run_at timing.
 */
object ContentScriptMatcher {
    /** True when [url] is included by at least one pattern and excluded by none. */
    fun matches(script: ContentScript, url: String): Boolean = script.matchesUrl(url)

    /**
     * Scripts that should be considered for [url]. A non-main frame is only
     * eligible when the script opts in with `all_frames: true`.
     */
    fun matchingScripts(
        manifest: ExtensionManifest,
        url: String,
        isMainFrame: Boolean = true,
    ): List<ContentScript> = manifest.contentScripts.filter { script ->
        (isMainFrame || script.allFrames) && matches(script, url)
    }
}
