package dev.cem.runtime.manifest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallManifestParserTest {
    // Trimmed but field-accurate view of the AdGuard AdBlocker 5.6.2.9 MV3 manifest.
    private val adGuardManifest = """
        {
          "update_url": "https://clients2.google.com/service/update2/crx",
          "version": "5.6.2.9",
          "manifest_version": 3,
          "name": "__MSG_name__",
          "description": "__MSG_description__",
          "short_name": "__MSG_short_name__",
          "author": "Adguard Software Ltd",
          "default_locale": "en",
          "minimum_chrome_version": "121",
          "icons": {
            "16": "assets/icons/on-16.png",
            "128": "assets/icons/on-128.png"
          },
          "content_scripts": [
            {
              "all_frames": true,
              "js": ["pages/content-script-start.js"],
              "matches": ["http://*/*", "https://*/*"],
              "match_about_blank": true,
              "run_at": "document_start"
            },
            {
              "all_frames": true,
              "js": ["pages/content-script-end.js"],
              "matches": ["http://*/*", "https://*/*"],
              "match_about_blank": true,
              "run_at": "document_end"
            },
            {
              "all_frames": true,
              "js": ["pages/subscribe.js"],
              "matches": ["http://*/*", "https://*/*"],
              "match_about_blank": false,
              "run_at": "document_end"
            },
            {
              "all_frames": false,
              "js": ["pages/thankyou.js"],
              "matches": [
                "*://*.adguard.com/*/thankyou.html*",
                "*://*.adguard.info/*/thankyou.html*",
                "*://*.adguard.app/*/thankyou.html*"
              ],
              "run_at": "document_start"
            },
            {
              "all_frames": false,
              "js": ["pages/import-configuration.js"],
              "matches": [
                "*://reports.adguard.com/*",
                "*://reports.adguard.info/*",
                "*://reports.adguard.app/*"
              ],
              "run_at": "document_end"
            }
          ],
          "action": {
            "default_icon": {
              "19": "assets/icons/on-19.png",
              "38": "assets/icons/on-38.png"
            },
            "default_title": "__MSG_name__",
            "default_popup": "pages/popup.html"
          },
          "background": {
            "service_worker": "pages/background.js"
          },
          "host_permissions": ["<all_urls>"],
          "permissions": [
            "tabs",
            "webRequest",
            "webNavigation",
            "storage",
            "unlimitedStorage",
            "contextMenus",
            "cookies",
            "declarativeNetRequest",
            "declarativeNetRequestFeedback",
            "scripting",
            "userScripts"
          ],
          "optional_permissions": ["privacy"],
          "declarative_net_request": {
            "rule_resources": [
              {
                "id": "ruleset_0",
                "enabled": false,
                "path": "filters/declarative/ruleset_0/ruleset_0.json"
              },
              {
                "id": "ruleset_2",
                "enabled": true,
                "path": "filters/declarative/ruleset_2/ruleset_2.json"
              }
            ]
          },
          "content_security_policy": {
            "extension_pages": "script-src 'self' 'wasm-unsafe-eval'; object-src 'self'"
          },
          "devtools_page": "pages/devtools.html",
          "options_page": "pages/options.html",
          "web_accessible_resources": [
            {
              "resources": ["web-accessible-resources/*"],
              "matches": ["http://*/*", "https://*/*"],
              "use_dynamic_url": true
            },
            {
              "resources": ["assets/fonts/Roboto-Flex-Regular.woff2"],
              "matches": ["http://*/*", "https://*/*"],
              "use_dynamic_url": true
            }
          ]
        }
    """.trimIndent()

    // Trimmed but field-accurate view of the Tampermonkey 5.5.1 MV3 manifest.
    private val tampermonkeyManifest = """
        {
          "update_url": "https://clients2.google.com/service/update2/crx",
          "manifest_version": 3,
          "minimum_chrome_version": "120",
          "action": {
            "default_icon": {
              "19": "images/icon_grey19.png",
              "38": "images/icon_grey38.png",
              "16": "images/icon_grey16.png",
              "24": "images/icon_grey24.png",
              "32": "images/icon_grey32.png"
            },
            "default_title": "Tampermonkey",
            "default_popup": "action.html"
          },
          "incognito": "split",
          "name": "__MSG_extName__",
          "short_name": "__MSG_extShortName__",
          "description": "__MSG_extDescription__",
          "default_locale": "en",
          "version": "5.5.1",
          "background": {
            "service_worker": "background.js"
          },
          "options_page": "options.html",
          "options_ui": {
            "page": "options.html",
            "open_in_tab": true
          },
          "offline_enabled": true,
          "storage": {
            "managed_schema": "schema.json"
          },
          "commands": {
            "toggle-enable": {
              "description": "Toggle enable state"
            },
            "open-dashboard": {
              "description": "Open dashboard"
            },
            "open-dashboard-with-running-scripts": {
              "description": "Open dashboard with the current tab's URL used as filter"
            },
            "open-new-script": {
              "description": "Open new script tab"
            }
          },
          "permissions": [
            "notifications",
            "unlimitedStorage",
            "tabs",
            "idle",
            "webNavigation",
            "webRequest",
            "webRequestBlocking",
            "storage",
            "contextMenus",
            "chrome://favicon/",
            "clipboardWrite",
            "cookies",
            "alarms",
            "declarativeNetRequestWithHostAccess",
            "scripting",
            "userScripts",
            "offscreen"
          ],
          "host_permissions": ["<all_urls>"],
          "optional_permissions": ["downloads"],
          "icons": {
            "32": "images/icon.png",
            "48": "images/icon48.png",
            "128": "images/icon128.png"
          }
        }
    """.trimIndent()

    @Test
    fun acceptsAdGuardManifestButOnlySchedulesExactlySupportedScripts() {
        val manifest = accepted(adGuardManifest)

        assertEquals(3, manifest.manifestVersion)
        assertEquals("__MSG_name__", manifest.name)
        assertEquals("5.6.2.9", manifest.version.text)
        assertEquals(5, manifest.declaredContentScripts.size)
        assertEquals(3, manifest.executableContentScripts.size)

        assertEquals(
            listOf(
                "pages/subscribe.js",
                "pages/thankyou.js",
                "pages/import-configuration.js",
            ),
            manifest.executableContentScripts.map { it.js.single() },
        )
        assertEquals(RunAt.DOCUMENT_END, manifest.executableContentScripts[0].runAt)
        assertTrue(manifest.executableContentScripts[0].allFrames)

        assertNull(manifest.declaredContentScripts[0].executable)
        assertNull(manifest.declaredContentScripts[1].executable)
        assertNotNull(feature(manifest, "$.content_scripts[0].match_about_blank"))
        assertNotNull(feature(manifest, "$.content_scripts[1].match_about_blank"))

        // match_about_blank=false adds no behaviour, so the script stays executable.
        assertNotNull(manifest.declaredContentScripts[2].executable)
        assertNull(feature(manifest, "$.content_scripts[2].match_about_blank"))

        // DNR is grantable for local rule management, not Chrome request interception.
        val localGrants = setOf("storage", "declarativeNetRequest", "userScripts")
        assertEquals(localGrants, manifest.executablePermissions)
        assertEquals(localGrants, manifest.runtimeManifest.permissions)

        assertHas(manifest, "$.permissions[0]", ManifestSupport.UNSUPPORTED) // tabs
        assertNull(feature(manifest, "$.permissions[7]")) // declarativeNetRequest
        assertHas(manifest, "$.permissions[8]", ManifestSupport.UNSUPPORTED) // declarativeNetRequestFeedback
        assertHas(manifest, "$.host_permissions[0]", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.background", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.action", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.declarative_net_request", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.web_accessible_resources", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.content_security_policy", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.options_page", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.devtools_page", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.minimum_chrome_version", ManifestSupport.UNSUPPORTED)

        assertFalse(manifest.isFullySupported)
        assertFalse(manifest.hasUnknownDeclarations)
        assertNotNull(manifest.rawManifest["declarative_net_request"])
    }

    @Test
    fun acceptsTampermonkeyManifestAndClassifiesUnknownPermission() {
        val manifest = accepted(tampermonkeyManifest)

        assertEquals("5.5.1", manifest.version.text)
        assertTrue(manifest.declaredContentScripts.isEmpty())
        assertTrue(manifest.executableContentScripts.isEmpty())
        assertEquals(setOf("storage", "alarms", "userScripts"), manifest.executablePermissions)

        assertHas(manifest, "$.permissions[2]", ManifestSupport.UNSUPPORTED) // tabs
        assertHas(manifest, "$.permissions[9]", ManifestSupport.UNKNOWN) // chrome://favicon/
        assertHas(manifest, "$.host_permissions[0]", ManifestSupport.UNSUPPORTED) // <all_urls>
        assertHas(manifest, "$.optional_permissions[0]", ManifestSupport.UNSUPPORTED) // downloads
        assertHas(manifest, "$.incognito", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.background", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.action", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.commands", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.options_page", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.options_ui", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.storage", ManifestSupport.UNSUPPORTED)
        assertHas(manifest, "$.minimum_chrome_version", ManifestSupport.UNSUPPORTED)

        assertTrue(manifest.hasUnknownDeclarations)
        assertFalse(manifest.isFullySupported)
    }

    @Test
    fun separatesUnsupportedPermissionsFromUnknownOnesWithoutExecutingThem() {
        val manifest = accepted(
            manifest(
                """"permissions":["storage","tabs","mysteryPermission"]""",
            ),
        )

        assertEquals(setOf("storage"), manifest.executablePermissions)
        assertEquals(setOf("storage"), manifest.runtimeManifest.permissions)
        assertEquals(
            ManifestSupport.UNSUPPORTED,
            feature(manifest, "$.permissions[1]")?.support,
        )
        assertEquals(
            ManifestSupport.UNKNOWN,
            feature(manifest, "$.permissions[2]")?.support,
        )
    }

    @Test
    fun unknownTopLevelDeclarationIsInstallableButSuppressesAllExecution() {
        val text = """
            {
              "manifest_version": 3,
              "name": "Future MV3",
              "version": "1",
              "mystery": true,
              "permissions": ["storage"],
              "content_scripts": [{
                "matches": ["http://localhost/*"],
                "js": ["a.js"]
              }]
            }
        """.trimIndent()

        val manifest = accepted(text)
        assertTrue(manifest.hasUnknownTopLevelDeclarations)
        assertEquals(
            ManifestSupport.UNKNOWN,
            feature(manifest, "$.mystery")?.support,
        )

        // Installation is allowed, but no script subset or permission is exposed.
        assertTrue(manifest.executableContentScripts.isEmpty())
        assertTrue(manifest.executablePermissions.isEmpty())
        assertTrue(manifest.runtimeManifest.permissions.isEmpty())
        assertNotNull(manifest.declaredContentScripts.single().executable)
        assertFalse(manifest.isFullySupported)

        // The legacy strict entry still rejects the same manifest.
        assertTrue(ManifestParser.parse(text) is ManifestParseResult.Rejected)
    }

    @Test
    fun rejectsStructurallyInvalidManifestRatherThanClassifyingIt() {
        assertHas(
            rejected(manifest(""""permissions":["storage",1]""")),
            "$.permissions[1]",
            ManifestIssueCode.WRONG_TYPE,
        )
        assertHas(
            rejected(manifest(""""description":1""")),
            "$.description",
            ManifestIssueCode.WRONG_TYPE,
        )
        assertHas(
            rejected(manifest(""""incognito":"sometimes"""")),
            "$.incognito",
            ManifestIssueCode.INVALID_VALUE,
        )
        assertHas(
            rejected("""{"manifest_version":2,"name":"X","version":"1"}"""),
            "$.manifest_version",
            ManifestIssueCode.UNSUPPORTED_VALUE,
        )
        assertHas(
            rejected(withScript("""{"matches":["http://example.com"],"js":["a.js"]}""")),
            "$.content_scripts[0].matches[0]",
            ManifestIssueCode.INVALID_MATCH_PATTERN,
        )
        assertHas(
            rejected(withScript("""{"matches":["http://localhost/*"],"js":["../a.js"]}""")),
            "$.content_scripts[0].js[0]",
            ManifestIssueCode.INVALID_RESOURCE_PATH,
        )
        assertHas(
            rejected(withScript("""{"matches":[],"js":["a.js"]}""")),
            "$.content_scripts[0].matches",
            ManifestIssueCode.INVALID_VALUE,
        )
        assertHas(
            rejected(withScript("""{"matches":["http://localhost/*"]}""")),
            "$.content_scripts[0].js",
            ManifestIssueCode.MISSING_FIELD,
        )
        assertHas(
            rejected("""{"manifest_version":3,"name":"A","name":"B","version":"1"}"""),
            "$",
            ManifestIssueCode.DUPLICATE_KEY,
        )
    }

    @Test
    fun neverSchedulesScriptsWhoseConditionsCannotBeAppliedExactly() {
        val cases = listOf(
            """{"matches":["http://localhost/*"],"js":["a.js"],"css":["a.css"]}""",
            """{"matches":["http://localhost/*"],"css":["a.css"]}""",
            """{"matches":["http://localhost/*"],"js":["a.js"],"match_about_blank":true}""",
            """{"matches":["http://localhost/*"],"js":["a.js"],"match_origin_as_fallback":true}""",
            """{"matches":["http://localhost/*"],"js":["a.js"],"include_globs":["*"]}""",
            """{"matches":["http://localhost/*"],"js":["a.js"],"exclude_globs":["*"]}""",
            """{"matches":["http://localhost/*"],"js":["a.js"],"world":"MAIN"}""",
            """{"matches":["http://localhost/*"],"js":["a.js"],"mysteryScheduling":true}""",
            """{"matches":["<all_urls>"],"js":["a.js"]}""",
            """{"matches":["file:///*"],"js":["a.js"]}""",
            """{"matches":["http://localhost/*","<all_urls>"],"js":["a.js"]}""",
            """{"matches":["http://localhost/*"],"exclude_matches":["<all_urls>"],"js":["a.js"]}""",
        )

        for (script in cases) {
            val manifest = accepted(withScript(script))
            val declared = manifest.declaredContentScripts.single()
            assertNull("script must be withheld for $script", declared.executable)
            assertTrue("script must be withheld for $script", manifest.executableContentScripts.isEmpty())
            assertTrue("script must report why for $script", declared.unsupported.isNotEmpty())
        }
    }

    @Test
    fun acceptsDefaultEquivalentUnsupportedValuesWithoutWithholdingScripts() {
        val cases = listOf(
            """{"matches":["http://localhost/*"],"js":["a.js"],"match_about_blank":false}""",
            """{"matches":["http://localhost/*"],"js":["a.js"],"match_origin_as_fallback":false}""",
            """{"matches":["http://localhost/*"],"js":["a.js"],"include_globs":[]}""",
            """{"matches":["http://localhost/*"],"js":["a.js"],"css":[]}""",
        )

        for (script in cases) {
            val manifest = accepted(withScript(script))
            assertNotNull("script should stay executable for $script", manifest.declaredContentScripts.single().executable)
            assertEquals(1, manifest.executableContentScripts.size)
        }
    }

    @Test
    fun classifiesUnsupportedContentScriptValuesInsteadOfRejectingTheInstall() {
        for (script in listOf(
            """{"matches":["http://localhost/*"],"js":["a.js"],"world":"MAIN"}""",
            """{"matches":["<all_urls>"],"js":["a.js"]}""",
        )) {
            val manifest = accepted(withScript(script))
            assertNull(manifest.declaredContentScripts.single().executable)
        }

        // A truly invalid value is still invalid, not merely unsupported.
        assertHas(
            rejected(withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"world":"main"}""")),
            "$.content_scripts[0].world",
            ManifestIssueCode.INVALID_VALUE,
        )
        assertHas(
            rejected(withScript("""{"matches":["http://localhost/*"],"js":["a.js"],"run_at":"soon"}""")),
            "$.content_scripts[0].run_at",
            ManifestIssueCode.INVALID_VALUE,
        )
    }

    @Test
    fun validatesResourceReferenceSyntaxEvenForUnsupportedDeclarations() {
        assertHas(
            rejected(manifest(""""background":{"service_worker":"../background.js"}""")),
            "$.background.service_worker",
            ManifestIssueCode.INVALID_RESOURCE_PATH,
        )
        assertHas(
            rejected(manifest(""""action":{"default_popup":"/popup.html"}""")),
            "$.action.default_popup",
            ManifestIssueCode.INVALID_RESOURCE_PATH,
        )
        assertHas(
            rejected(
                manifest(
                    """"declarative_net_request":{"rule_resources":[{"id":"x","enabled":true,"path":"a.js?x"}]}""",
                ),
            ),
            "$.declarative_net_request.rule_resources[0].path",
            ManifestIssueCode.INVALID_RESOURCE_PATH,
        )
        assertHas(
            rejected(
                manifest(
                    """"web_accessible_resources":[{"resources":["../escape.js"],"matches":["http://*/*"]}]""",
                ),
            ),
            "$.web_accessible_resources[0].resources[0]",
            ManifestIssueCode.INVALID_RESOURCE_PATH,
        )
        assertHas(
            rejected(manifest(""""options_page":"/options.html"""")),
            "$.options_page",
            ManifestIssueCode.INVALID_RESOURCE_PATH,
        )
        assertHas(
            rejected(withScript("""{"matches":["http://localhost/*"],"js":["*.js"]}""")),
            "$.content_scripts[0].js[0]",
            ManifestIssueCode.INVALID_RESOURCE_PATH,
        )

        // A syntactically valid declaration stays installable but unsupported.
        val manifest = accepted(manifest(""""background":{"service_worker":"background.js"}"""))
        assertHas(manifest, "$.background", ManifestSupport.UNSUPPORTED)
        assertTrue(manifest.executableContentScripts.isEmpty())
    }

    @Test
    fun acceptsExtensionRootReferencesForWorkerDnrAndWebResources() {
        val rootDeclarations = """
            "background":{"service_worker":"/js/background.js","type":"module"},
            "declarative_net_request":{"rule_resources":[{"id":"base","enabled":true,"path":"/rules/main.json"}]},
            "web_accessible_resources":[{"resources":["/strictblock.html"],"matches":["http://*/*"]}]
        """.trimIndent()
        val parsed = accepted(manifest(rootDeclarations))
        assertHas(parsed, "$.background", ManifestSupport.UNSUPPORTED)
        assertHas(parsed, "$.declarative_net_request", ManifestSupport.UNSUPPORTED)
        assertHas(parsed, "$.web_accessible_resources", ManifestSupport.UNSUPPORTED)
        assertTrue(parsed.executableContentScripts.isEmpty())
        for (path in listOf("//example.com/main.js", "/../main.js", "/")) {
            assertHas(
                rejected(manifest(""""background":{"service_worker":"$path"}""")),
                "$.background.service_worker",
                ManifestIssueCode.INVALID_RESOURCE_PATH,
            )
        }
    }

    @Test
    fun runtimeManifestIsNeverAWidenedOrNarrowedContentScriptList() {
        val manifest = accepted(
            withScript(
                """{"matches":["http://localhost/*","<all_urls>"],"js":["a.js"],"run_at":"document_end"}""",
            ),
        )

        assertTrue(manifest.runtimeManifest.contentScripts.isEmpty())
        assertNull(manifest.declaredContentScripts.single().executable)
        val feature = feature(manifest, "$.content_scripts[0].matches[1]")
        assertNotNull(feature)
        assertEquals(ManifestSupport.UNSUPPORTED, feature?.support)
    }

    @Test
    fun legacyStrictParserRemainsStricterThanInstallationMode() {
        val commonManifest =
            """{"manifest_version":3,"name":"X","version":"1","host_permissions":["<all_urls>"],"permissions":["storage"]}"""

        assertTrue(ManifestParser.parse(commonManifest) is ManifestParseResult.Rejected)

        val installed = ManifestParser.parseForInstallationOrThrow(commonManifest)
        assertEquals(listOf("<all_urls>"), installed.hostPermissions)
        assertTrue(installed.executableContentScripts.isEmpty())

        val unsupportedPermission =
            """{"manifest_version":3,"name":"X","version":"1","permissions":["tabs"]}"""
        assertTrue(ManifestParser.parse(unsupportedPermission) is ManifestParseResult.Rejected)
        assertEquals(
            ManifestSupport.UNSUPPORTED,
            feature(ManifestParser.parseForInstallationOrThrow(unsupportedPermission), "$.permissions[0]")?.support,
        )
    }

    @Test
    fun installationModeUsesTheSharedStrictJsonPreScan() {
        assertHas(
            rejected("""{"manifest_version":3,"name":"A","name":"B","version":"1"}"""),
            "$",
            ManifestIssueCode.DUPLICATE_KEY,
        )
        assertHas(
            rejected("""{"manifest_version":3,"name":"X","version":"1","x":${"[".repeat(5_000)}null${"]".repeat(5_000)}}"""),
            "$",
            ManifestIssueCode.LIMIT_EXCEEDED,
        )
        assertHas(
            rejected("""{"manifest_version":3,"name":"X","version":"1",}"""),
            "$",
            ManifestIssueCode.INVALID_JSON,
        )
    }

    private fun feature(manifest: InstallableManifest, path: String): ManifestFeature? =
        manifest.unsupported.firstOrNull { it.path == path }

    private fun assertHas(manifest: InstallableManifest, path: String, support: ManifestSupport) {
        val actual = feature(manifest, path)
        assertNotNull("expected a feature at $path in ${manifest.unsupported}", actual)
        assertEquals("support at $path", support, actual?.support)
    }

    private fun manifest(extra: String): String =
        """{"manifest_version":3,"name":"CEM test","version":"1.0"${if (extra.isEmpty()) "" else ",$extra"}}"""

    private fun withScript(script: String): String =
        """{"manifest_version":3,"name":"CEM test","version":"1.0","content_scripts":[$script]}"""

    private fun accepted(text: String): InstallableManifest {
        val result = InstallManifestParser.parse(text)
        assertTrue("expected acceptance but got $result", result is InstallManifestParseResult.Accepted)
        return (result as InstallManifestParseResult.Accepted).manifest
    }

    private fun rejected(text: String): List<ManifestIssue> {
        val result = InstallManifestParser.parse(text)
        assertTrue("expected rejection but got $result", result is InstallManifestParseResult.Rejected)
        return (result as InstallManifestParseResult.Rejected).issues
    }

    private fun assertHas(
        issues: List<ManifestIssue>,
        path: String,
        code: ManifestIssueCode,
    ) {
        assertTrue(
            "expected $path/$code in $issues",
            issues.any { it.path == path && it.code == code },
        )
    }
}
