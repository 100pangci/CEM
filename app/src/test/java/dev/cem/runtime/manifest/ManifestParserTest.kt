package dev.cem.runtime.manifest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.function.ThrowingRunnable

class ManifestParserTest {
    // Exact text of tests/fixtures/extension-a/manifest.json.
    private val fixtureA = """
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
    """.trimIndent()

    // Exact text of tests/fixtures/extension-b/manifest.json.
    private val fixtureB = """
        {
          "manifest_version": 3,
          "name": "CEM World B Fixture",
          "version": "1.0",
          "content_scripts": [{
            "matches": ["http://localhost/*", "http://127.0.0.1/*"],
            "js": ["content.js"],
            "run_at": "document_start",
            "world": "ISOLATED",
            "all_frames": true
          }]
        }
    """.trimIndent()

    @Test
    fun acceptsExactFixtureA() {
        val manifest = accepted(fixtureA)

        assertEquals(3, manifest.manifestVersion)
        assertEquals("CEM World A Fixture", manifest.name)
        assertEquals("1.0", manifest.version.text)
        assertEquals(1, manifest.contentScripts.size)

        val script = manifest.contentScripts.single()
        assertEquals(listOf("http://localhost/*", "http://127.0.0.1/*"), script.matches.map { it.source })
        assertEquals(emptyList<MatchPattern>(), script.excludeMatches)
        assertEquals(listOf("content.js"), script.js)
        assertEquals(RunAt.DOCUMENT_START, script.runAt)
        assertEquals(World.ISOLATED, script.world)
        assertTrue(script.allFrames)
        assertTrue(script.matchesUrl("http://localhost:8080/first.html"))
        assertTrue(script.matchesUrl("http://127.0.0.1/first.html"))
        assertFalse(script.matchesUrl("https://localhost/first.html"))
    }

    @Test
    fun acceptsExactFixtureB() {
        val manifest = accepted(fixtureB)

        assertEquals("CEM World B Fixture", manifest.name)
        assertEquals(2, manifest.contentScripts.single().matches.size)
    }

    @Test
    fun appliesChromeDefaultsForOptionalContentScriptFields() {
        val manifest = accepted(withScript("""{"matches":["http://localhost/*"],"js":["a.js"]}"""))
        val script = manifest.contentScripts.single()

        assertEquals(emptyList<MatchPattern>(), script.excludeMatches)
        assertEquals(RunAt.DOCUMENT_IDLE, script.runAt)
        assertEquals(World.ISOLATED, script.world)
        assertFalse(script.allFrames)
    }

    @Test
    fun acceptsManifestWithoutContentScripts() {
        val manifest = accepted("""{"manifest_version":3,"name":"CEM test","version":"1"}""")
        assertTrue(manifest.contentScripts.isEmpty())
    }

    @Test
    fun iconsAreBoundedLocalManifestResources() {
        val prefix = """{"manifest_version":3,"name":"Icon fixture","version":"1","icons": """
        assertEquals(mapOf(16 to "icons/16.png", 48 to "icons/48.png"),
            accepted(prefix + """{"16":"icons/16.png","48":"icons/48.png"}}""").icons)
        assertHas(rejected(prefix + """{"016":"icon.png"}}"""), "$.icons", ManifestIssueCode.INVALID_VALUE)
        assertHas(rejected(prefix + """{"32":"../outside.png"}}"""), "$.icons.32", ManifestIssueCode.INVALID_RESOURCE_PATH)
        assertHas(rejected(prefix + """{"32":"https://example.test/icon.png"}}"""), "$.icons.32", ManifestIssueCode.INVALID_RESOURCE_PATH)
    }

    @Test
    fun acceptsAllSupportedRunAtValues() {
        for (runAt in listOf("document_start", "document_end", "document_idle")) {
            val manifest = accepted(
                withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"run_at":"$runAt"}"""),
            )
            assertEquals(runAt, manifest.contentScripts.single().runAt.wireName)
        }
    }

    @Test
    fun rejectsWrongManifestVersion() {
        var issues = rejected("""{"manifest_version":2,"name":"X","version":"1"}""")
        assertHas(issues, "$.manifest_version", ManifestIssueCode.UNSUPPORTED_VALUE)

        issues = rejected("""{"manifest_version":"3","name":"X","version":"1"}""")
        assertHas(issues, "$.manifest_version", ManifestIssueCode.WRONG_TYPE)

        issues = rejected("""{"manifest_version":3.0,"name":"X","version":"1"}""")
        assertHas(issues, "$.manifest_version", ManifestIssueCode.INVALID_VALUE)

        issues = rejected("""{"name":"X","version":"1"}""")
        assertHas(issues, "$.manifest_version", ManifestIssueCode.MISSING_FIELD)
    }

    @Test
    fun rejectsMissingOrInvalidNameAndVersion() {
        var issues = rejected("""{"manifest_version":3,"version":"1"}""")
        assertHas(issues, "$.name", ManifestIssueCode.MISSING_FIELD)

        issues = rejected("""{"manifest_version":3,"name":"","version":"1"}""")
        assertHas(issues, "$.name", ManifestIssueCode.INVALID_VALUE)

        issues = rejected("""{"manifest_version":3,"name":"${"x".repeat(76)}","version":"1"}""")
        assertHas(issues, "$.name", ManifestIssueCode.LIMIT_EXCEEDED)

        issues = rejected("""{"manifest_version":3,"name":12,"version":"1"}""")
        assertHas(issues, "$.name", ManifestIssueCode.WRONG_TYPE)

        issues = rejected("""{"manifest_version":3,"name":"X"}""")
        assertHas(issues, "$.version", ManifestIssueCode.MISSING_FIELD)

        issues = rejected("""{"manifest_version":3,"name":"X","version":1}""")
        assertHas(issues, "$.version", ManifestIssueCode.WRONG_TYPE)

        for (version in listOf("", "1.0.0.0.0", "01", "65536", "1..2", "1.a", "-1")) {
            issues = rejected("""{"manifest_version":3,"name":"X","version":"$version"}""")
            assertHas(issues, "$.version", ManifestIssueCode.INVALID_VALUE, "for version '$version'")
        }
    }

    @Test
    fun rejectsUnknownAndUnsupportedTopLevelFields() {
        val issues = rejected(
            """{"manifest_version":3,"name":"X","version":"1","host_permissions":[],"mystery":true}""",
        )

        assertHas(issues, "$.host_permissions", ManifestIssueCode.UNSUPPORTED_FIELD)
        assertHas(issues, "$.mystery", ManifestIssueCode.UNKNOWN_FIELD)
    }

    @Test
    fun acceptsOnlySupportedPermissionsAndRejectsAmbiguousJson() {
        val prefix = """{"manifest_version":3,"name":"X","version":"1","""
        assertEquals(setOf("storage"), accepted(prefix + """"permissions":["storage"]}""").permissions)
        assertHas(rejected(prefix + """"permissions":["tabs"]}"""),
            "$.permissions[0]", ManifestIssueCode.UNSUPPORTED_VALUE)
        assertHas(rejected(prefix + """"key":"not-der"}"""), "$.key", ManifestIssueCode.INVALID_VALUE)
        assertHas(rejected(prefix + """"name":"Y"}"""), "$", ManifestIssueCode.DUPLICATE_KEY)
        assertHas(rejected(prefix + """"content_scripts":[{"js":[],"js":[]}]}"""), "$", ManifestIssueCode.DUPLICATE_KEY)
        assertHas(rejected(prefix + """"content_scripts":${"[".repeat(5000)}null${"]".repeat(5000)}}"""),
            "$", ManifestIssueCode.LIMIT_EXCEEDED)
    }

    @Test
    fun rejectsUnknownAndUnsupportedContentScriptFields() {
        val issues = rejected(
            withScript(
                """{"matches":["http://localhost/*"],"js":["a.js"],"css":["a.css"],"include_globs":["*"],"mystery":1}""",
            ),
        )

        assertHas(issues, "$.content_scripts[0].css", ManifestIssueCode.UNSUPPORTED_FIELD)
        assertHas(issues, "$.content_scripts[0].include_globs", ManifestIssueCode.UNSUPPORTED_FIELD)
        assertHas(issues, "$.content_scripts[0].mystery", ManifestIssueCode.UNKNOWN_FIELD)
    }

    @Test
    fun rejectsInvalidContentScriptShapes() {
        var issues = rejected(
            """{"manifest_version":3,"name":"X","version":"1","content_scripts":{}}""",
        )
        assertHas(issues, "$.content_scripts", ManifestIssueCode.WRONG_TYPE)

        issues = rejected(
            """{"manifest_version":3,"name":"X","version":"1","content_scripts":[[]]}""",
        )
        assertHas(issues, "$.content_scripts[0]", ManifestIssueCode.WRONG_TYPE)

        issues = rejected(withScript("""{"js":["a.js"]}"""))
        assertHas(issues, "$.content_scripts[0].matches", ManifestIssueCode.MISSING_FIELD)

        issues = rejected(withScript("""{"matches":[],"js":["a.js"]}"""))
        assertHas(issues, "$.content_scripts[0].matches", ManifestIssueCode.INVALID_VALUE)

        issues = rejected(withScript("""{"matches":"http://localhost/*","js":["a.js"]}"""))
        assertHas(issues, "$.content_scripts[0].matches", ManifestIssueCode.WRONG_TYPE)

        issues = rejected(withScript("""{"matches":[1],"js":["a.js"]}"""))
        assertHas(issues, "$.content_scripts[0].matches[0]", ManifestIssueCode.WRONG_TYPE)

        issues = rejected(withScript("""{"matches":["http://localhost/*"]}"""))
        assertHas(issues, "$.content_scripts[0].js", ManifestIssueCode.MISSING_FIELD)

        issues = rejected(withScript("""{"matches":["http://localhost/*"],"js":[]}"""))
        assertHas(issues, "$.content_scripts[0].js", ManifestIssueCode.INVALID_VALUE)

        issues = rejected(withScript("""{"matches":["http://localhost/*"],"js":"a.js"}"""))
        assertHas(issues, "$.content_scripts[0].js", ManifestIssueCode.WRONG_TYPE)

        issues = rejected(withScript("""{"matches":["http://localhost/*"],"js":[1]}"""))
        assertHas(issues, "$.content_scripts[0].js[0]", ManifestIssueCode.WRONG_TYPE)
    }

    @Test
    fun rejectsInvalidOrUnsupportedMatchPatterns() {
        for (pattern in listOf(
            "file:///*",
            "<all_urls>",
            "http://example.com",
            "http://example.com:8080/*",
            "https://*foo.com/*",
            "http://example.com/a?b",
        )) {
            val issues = rejected(withScript("""{"matches":["$pattern"],"js":["a.js"]}"""))
            assertHas(
                issues,
                "$.content_scripts[0].matches[0]",
                ManifestIssueCode.INVALID_MATCH_PATTERN,
                "for pattern '$pattern'",
            )
        }

        val issues = rejected(
            withScript(
                """{"matches":["http://localhost/*"],"exclude_matches":["not-a-pattern"],"js":["a.js"]}""",
            ),
        )
        assertHas(issues, "$.content_scripts[0].exclude_matches[0]", ManifestIssueCode.INVALID_MATCH_PATTERN)
    }

    @Test
    fun acceptsRelativeScriptPathsAndRejectsUnsafeOnes() {
        accepted(withScript("""{"matches":["http://localhost/*"],"js":["dir/content.js"]}"""))

        val unsafe = listOf(
            "../content.js",
            "/content.js",
            "dir\\content.js",
            "dir//content.js",
            "./content.js",
            "http://example.test/a.js",
            "a.js?x",
            "a.js#x",
            " ",
        )
        for (path in unsafe) {
            val escaped = path.replace("\\", "\\\\")
            val issues = rejected(
                withScript("""{"matches":["http://localhost/*"],"js":["$escaped"]}"""),
            )
            assertHas(
                issues,
                "$.content_scripts[0].js[0]",
                ManifestIssueCode.INVALID_RESOURCE_PATH,
                "for path '$path'",
            )
        }
    }

    @Test
    fun rejectsUnsupportedExecutionSettings() {
        var issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"run_at":"soon"}"""),
        )
        assertHas(issues, "$.content_scripts[0].run_at", ManifestIssueCode.INVALID_VALUE)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"run_at":1}"""),
        )
        assertHas(issues, "$.content_scripts[0].run_at", ManifestIssueCode.WRONG_TYPE)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"world":"MAIN"}"""),
        )
        assertHas(issues, "$.content_scripts[0].world", ManifestIssueCode.UNSUPPORTED_VALUE)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"world":"main"}"""),
        )
        assertHas(issues, "$.content_scripts[0].world", ManifestIssueCode.INVALID_VALUE)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"world":false}"""),
        )
        assertHas(issues, "$.content_scripts[0].world", ManifestIssueCode.WRONG_TYPE)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"all_frames":"true"}"""),
        )
        assertHas(issues, "$.content_scripts[0].all_frames", ManifestIssueCode.WRONG_TYPE)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"all_frames":1}"""),
        )
        assertHas(issues, "$.content_scripts[0].all_frames", ManifestIssueCode.WRONG_TYPE)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"all_frames":null}"""),
        )
        assertHas(issues, "$.content_scripts[0].all_frames", ManifestIssueCode.WRONG_TYPE)
    }

    @Test
    fun rejectsMalformedJsonAndNonObjectRoot() {
        var issues = rejected("")
        assertHas(issues, "$", ManifestIssueCode.INVALID_JSON)

        issues = rejected("{")
        assertHas(issues, "$", ManifestIssueCode.INVALID_JSON)

        issues = rejected("""{"manifest_version":3,"name":"X","version":"1",}""")
        assertHas(issues, "$", ManifestIssueCode.INVALID_JSON)

        issues = rejected("""[]""")
        assertHas(issues, "$", ManifestIssueCode.WRONG_TYPE)

        issues = rejected("""null""")
        assertHas(issues, "$", ManifestIssueCode.WRONG_TYPE)
    }

    @Test
    fun enforcesEveryConfiguredLimit() {
        var issues = rejected(
            """{"manifest_version":3,"name":"X","version":"1"}""",
            ManifestLimits(maxManifestChars = 10),
        )
        assertHas(issues, "$", ManifestIssueCode.LIMIT_EXCEEDED)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js"]}"""),
            ManifestLimits(maxJsonDepth = 2),
        )
        assertHas(issues, "$", ManifestIssueCode.LIMIT_EXCEEDED)

        val twoScripts = """[
            {"matches":["http://localhost/*"],"js":["a.js"]},
            {"matches":["http://127.0.0.1/*"],"js":["b.js"]}
        ]"""
        issues = rejected(
            """{"manifest_version":3,"name":"X","version":"1","content_scripts":$twoScripts}""",
            ManifestLimits(maxContentScripts = 1),
        )
        assertHas(issues, "$.content_scripts", ManifestIssueCode.LIMIT_EXCEEDED)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*","http://127.0.0.1/*"],"js":["a.js"]}"""),
            ManifestLimits(maxPatternsPerList = 1),
        )
        assertHas(issues, "$.content_scripts[0].matches", ManifestIssueCode.LIMIT_EXCEEDED)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js","b.js"]}"""),
            ManifestLimits(maxJsFiles = 1),
        )
        assertHas(issues, "$.content_scripts[0].js", ManifestIssueCode.LIMIT_EXCEEDED)

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["a.js"]}"""),
            ManifestLimits(maxMatchPatternChars = 10),
        )
        assertHas(
            issues,
            "$.content_scripts[0].matches[0]",
            ManifestIssueCode.INVALID_MATCH_PATTERN,
        )

        issues = rejected(
            withScript("""{"matches":["http://localhost/*"],"js":["content.js"]}"""),
            ManifestLimits(maxResourcePathChars = 3),
        )
        assertHas(issues, "$.content_scripts[0].js[0]", ManifestIssueCode.LIMIT_EXCEEDED)

        issues = rejected(
            """{"manifest_version":3,"name":"XY","version":"1"}""",
            ManifestLimits(maxNameChars = 1),
        )
        assertHas(issues, "$.name", ManifestIssueCode.LIMIT_EXCEEDED)
    }

    @Test
    fun reportsMultipleIndependentIssues() {
        val issues = rejected(
            """{"manifest_version":3,"name":"","version":"1","optional_permissions":[],"content_scripts":[{"matches":[],"js":[],"run_at":"soon"}]}""",
        )

        assertHas(issues, "$.name", ManifestIssueCode.INVALID_VALUE)
        assertHas(issues, "$.optional_permissions", ManifestIssueCode.UNSUPPORTED_FIELD)
        assertHas(issues, "$.content_scripts[0].matches", ManifestIssueCode.INVALID_VALUE)
        assertHas(issues, "$.content_scripts[0].js", ManifestIssueCode.INVALID_VALUE)
        assertHas(issues, "$.content_scripts[0].run_at", ManifestIssueCode.INVALID_VALUE)
    }

    @Test
    fun parseOrThrowCarriesStructuredIssues() {
        val exception = assertThrows(
            ManifestValidationException::class.java,
            ThrowingRunnable {
                ManifestParser.parseOrThrow("""{"manifest_version":3,"version":"1"}""")
            },
        )

        assertEquals(listOf("$.name"), exception.issues.map { it.path })
        assertEquals(ManifestIssueCode.MISSING_FIELD, exception.issues.single().code)
    }

    private fun withScript(script: String): String =
        """{"manifest_version":3,"name":"CEM test","version":"1.0","content_scripts":[$script]}"""

    private fun accepted(
        text: String,
        limits: ManifestLimits = ManifestLimits.DEFAULT,
    ): ExtensionManifest {
        val result = ManifestParser.parse(text, limits)
        assertTrue("expected acceptance but got $result", result is ManifestParseResult.Accepted)
        return (result as ManifestParseResult.Accepted).manifest
    }

    private fun rejected(
        text: String,
        limits: ManifestLimits = ManifestLimits.DEFAULT,
    ): List<ManifestIssue> {
        val result = ManifestParser.parse(text, limits)
        assertTrue("expected rejection but got $result", result is ManifestParseResult.Rejected)
        return (result as ManifestParseResult.Rejected).issues
    }

    private fun assertHas(
        issues: List<ManifestIssue>,
        path: String,
        code: ManifestIssueCode,
        detail: String = "",
    ) {
        assertTrue(
            "expected $path/$code $detail in $issues",
            issues.any { it.path == path && it.code == code },
        )
    }
}
