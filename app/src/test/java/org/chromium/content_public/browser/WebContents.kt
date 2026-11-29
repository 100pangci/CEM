package org.chromium.content_public.browser

/** Test-only candidate that fails if the probe inadvertently initializes it. */
object WebContents {
    init {
        error("The class visibility probe must not run class initializers")
    }
}
