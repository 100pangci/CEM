package dev.cem.runtime.manifest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentScriptMatcherTest {
    @Test
    fun fixtureScriptMatchesMainAndSubFramesBecauseAllFramesIsTrue() {
        val manifest = ManifestParser.parseOrThrow(
            """
            {
              "manifest_version": 3,
              "name": "CEM World A Fixture",
              "version": "1.0",
              "content_scripts": [{
                "matches": ["http://localhost/*", "http://127.0.0.1/*"],
                "js": ["content.js"],
                "run_at": "document_start",
                "world": "ISOLATED",
                "all_frames": true
              }]
            }
            """.trimIndent(),
        )

        val mainFrame = ContentScriptMatcher.matchingScripts(
            manifest,
            "http://localhost:8080/first.html",
            isMainFrame = true,
        )
        assertEquals(1, mainFrame.size)
        assertTrue(mainFrame.single().allFrames)

        val subFrame = ContentScriptMatcher.matchingScripts(
            manifest,
            "http://127.0.0.1:8080/child",
            isMainFrame = false,
        )
        assertEquals(1, subFrame.size)

        assertTrue(
            ContentScriptMatcher.matchingScripts(
                manifest,
                "https://localhost/first.html",
                isMainFrame = true,
            ).isEmpty(),
        )
    }

    @Test
    fun allFramesDefaultsToMainFrameOnly() {
        val manifest = manifestWith(
            """{"matches":["http://localhost/*"],"js":["a.js"]}""",
        )

        assertEquals(1, ContentScriptMatcher.matchingScripts(manifest, "http://localhost/a").size)
        assertTrue(
            ContentScriptMatcher.matchingScripts(
                manifest,
                "http://localhost/a",
                isMainFrame = false,
            ).isEmpty(),
        )
    }

    @Test
    fun excludeMatchesWinsOverIncludeMatches() {
        val manifest = manifestWith(
            """{"matches":["http://localhost/*"],"exclude_matches":["http://localhost/private/*"],"js":["a.js"]}""",
        )

        assertEquals(1, ContentScriptMatcher.matchingScripts(manifest, "http://localhost/public/x").size)
        assertTrue(ContentScriptMatcher.matchingScripts(manifest, "http://localhost/private/x").isEmpty())
        assertTrue(ContentScriptMatcher.matchingScripts(manifest, "http://127.0.0.1/private/x").isEmpty())
    }

    @Test
    fun preservesManifestOrderAndKeepsOnlyMatchingScripts() {
        val manifest = manifestWith(
            """{"matches":["http://localhost/a*"],"js":["a.js"]}""",
            """{"matches":["http://127.0.0.1/*"],"js":["b.js"]}""",
            """{"matches":["http://localhost/*"],"js":["c.js"],"all_frames":true}""",
        )

        val main = ContentScriptMatcher.matchingScripts(manifest, "http://localhost/abc")
        assertEquals(listOf("a.js", "c.js"), main.map { it.js.single() })

        val sub = ContentScriptMatcher.matchingScripts(
            manifest,
            "http://localhost/abc",
            isMainFrame = false,
        )
        assertEquals(listOf("c.js"), sub.map { it.js.single() })

        assertFalse(ContentScriptMatcher.matches(manifest.contentScripts[1], "http://localhost/abc"))
        assertTrue(ContentScriptMatcher.matches(manifest.contentScripts[0], "http://localhost/abc"))
    }

    private fun manifestWith(vararg scripts: String): ExtensionManifest {
        val contentScripts = scripts.joinToString(prefix = "[", postfix = "]")
        return ManifestParser.parseOrThrow(
            """{"manifest_version":3,"name":"CEM test","version":"1","content_scripts":$contentScripts}""",
        )
    }
}
