package dev.cem.runtime.pages

import dev.cem.contract.CapabilityStatus
import dev.cem.contract.ProfileKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ExtensionPageManagerTest {
    private lateinit var fixture: PageFixture

    @Before
    fun setUp() {
        fixture = PageFixture()
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun openRequiresAnEnabledInstallation() {
        val extension = fixture.install(enabled = false)
        val manager = fixture.manager()
        val rejected = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.DISABLED, rejected.reason)

        fixture.setEnabled(extension.id, true)
        val started = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Started
        assertEquals(ExtensionPageKind.POPUP, started.launch.kind)
        assertTrue(started.launch.token.length >= 32)
        assertTrue(started.launch.startUrl.startsWith("https://${extension.id}"))
        assertTrue(started.launch.startUrl.endsWith("/popup.html"))
        assertEquals(ExtensionPagePresentation.DIALOG, started.launch.presentation)
    }

    @Test
    fun missingInstallationAndInvalidRequestFailClosed() {
        val manager = fixture.manager()
        val missing = manager.open(pageRequest("a".repeat(32))) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.NOT_INSTALLED, missing.reason)

        val invalidId = manager.open(pageRequest("not-an-extension-id")) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.INVALID_REQUEST, invalidId.reason)

        val incognito = manager.open(
            pageRequest("a".repeat(32), profile = ProfileKey("private", incognito = true)),
        ) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.INCOGNITO_UNSUPPORTED, incognito.reason)
    }

    @Test
    fun openAndClaimServesOnlyDeclaredPageResources() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val (launch, handle) = openAndClaim(manager, extension.id)

        val loaded = manager.load(handle, launch.startUrl) as ExtensionPageLoadResult.Loaded
        assertEquals("text/html", loaded.mime)
        assertEquals(PAGE_POPUP_HTML, String(loaded.bytes, Charsets.UTF_8))
        assertEquals(
            ExtensionPageSecurityPolicy.STATIC_CONTENT_SECURITY_POLICY,
            loaded.headers["Content-Security-Policy"],
        )
        assertEquals("nosniff", loaded.headers["X-Content-Type-Options"])
        assertEquals("same-origin", loaded.headers["Cross-Origin-Opener-Policy"])
        assertEquals("same-origin", loaded.headers["Cross-Origin-Resource-Policy"])

        val asset = manager.load(
            handle,
            ExtensionPageUrl.startUrl(extension.id, "assets/popup.js") + "?cache=1#fragment",
        ) as ExtensionPageLoadResult.Loaded
        assertEquals("text/javascript", asset.mime)
        assertEquals(PAGE_POPUP_JS, String(asset.bytes, Charsets.UTF_8))
    }

    @Test
    fun productionStaticPolicyOpensInstalledPagesWithoutScriptExecution() {
        val extension = fixture.install()
        val manager = fixture.manager(policy = ExtensionPageHostPolicy.productionStaticPages)
        val (launch, handle) = openAndClaim(manager, extension.id)

        assertTrue(manager.diagnostics().pageHostEnabled)
        assertFalse(launch.info.javaScriptEnabled)
        assertEquals(
            ExtensionPageSecurityPolicy.STATIC_CONTENT_SECURITY_POLICY,
            (manager.load(handle, launch.startUrl) as ExtensionPageLoadResult.Loaded)
                .headers["Content-Security-Policy"],
        )
        assertTrue(manager.navigationAllowed(handle, launch.startUrl).allowed)
        val foreign = "b".repeat(32)
        val rejected = manager.load(
            handle,
            ExtensionPageUrl.startUrl(foreign, "popup.html"),
        ) as ExtensionPageLoadResult.Rejected
        assertEquals(ExtensionPageFailureReason.NAVIGATION_BLOCKED, rejected.reason)
        assertFalse(manager.navigationAllowed(handle, ExtensionPageUrl.startUrl(foreign, "popup.html")).allowed)
    }

    @Test
    fun productionStaticPolicyServesRawSameOriginModulesWithoutExecutingScripts() {
        val moduleSource = "document.title = 'must not run';"
        val extension = fixture.install(
            files = mapOf(
                "popup.html" to "<script type=\"module\" src=\"assets/popup.mjs\"></script>".toByteArray(),
                "assets/popup.mjs" to moduleSource.toByteArray(),
            ),
        )
        val manager = fixture.manager(policy = ExtensionPageHostPolicy.productionStaticPages)
        val (launch, handle) = openAndClaim(manager, extension.id)

        assertFalse(launch.info.javaScriptEnabled)
        val document = manager.load(handle, launch.startUrl) as ExtensionPageLoadResult.Loaded
        assertTrue(String(document.bytes, Charsets.UTF_8).contains("type=\"module\""))
        assertEquals(
            ExtensionPageSecurityPolicy.STATIC_CONTENT_SECURITY_POLICY,
            document.headers["Content-Security-Policy"],
        )

        val moduleUrl = ExtensionPageUrl.startUrl(extension.id, "assets/popup.mjs")
        assertTrue(manager.navigationAllowed(handle, moduleUrl).allowed)
        val module = manager.load(handle, moduleUrl) as ExtensionPageLoadResult.Loaded
        assertEquals("text/javascript", module.mime)
        assertEquals(moduleSource, String(module.bytes, Charsets.UTF_8))
        assertEquals(
            ExtensionPageSecurityPolicy.STATIC_CONTENT_SECURITY_POLICY,
            module.headers["Content-Security-Policy"],
        )
    }

    @Test
    fun scriptExecutionRequiresSeparatePerExtensionPolicyAllowlist() {
        val scriptScoped = fixture.install()
        val staticOnly = fixture.install(manifest = pageManifest(version = "2.0"))
        assertFalse(scriptScoped.id == staticOnly.id)
        val manager = fixture.manager(
            policy = ExtensionPageHostPolicy(
                allowedExtensionIds = setOf(scriptScoped.id, staticOnly.id),
                scriptExecutionExtensionIds = setOf(scriptScoped.id),
            ),
        )
        val (scriptLaunch, scriptHandle) = openAndClaim(manager, scriptScoped.id)
        val (staticLaunch, staticHandle) = openAndClaim(manager, staticOnly.id)

        assertTrue(scriptLaunch.info.javaScriptEnabled)
        assertFalse(staticLaunch.info.javaScriptEnabled)
        assertEquals(
            ExtensionPageSecurityPolicy.CONTENT_SECURITY_POLICY,
            (manager.load(scriptHandle, scriptLaunch.startUrl) as ExtensionPageLoadResult.Loaded)
                .headers["Content-Security-Policy"],
        )
        assertEquals(
            ExtensionPageSecurityPolicy.STATIC_CONTENT_SECURITY_POLICY,
            (manager.load(staticHandle, staticLaunch.startUrl) as ExtensionPageLoadResult.Loaded)
                .headers["Content-Security-Policy"],
        )
    }

    @Test
    fun launchTokenIsSingleUse() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val started = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Started
        assertTrue(manager.claim(started.launch.token) is ExtensionPageClaimResult.Claimed)
        val second = manager.claim(started.launch.token) as ExtensionPageClaimResult.Rejected
        assertEquals(ExtensionPageFailureReason.INVALID_TOKEN, second.reason)
    }

    @Test
    fun launchTokenExpiresUnclaimed() {
        var now = 1_000L
        val extension = fixture.install()
        val manager = fixture.manager(clock = { now })
        val started = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Started
        now += ExtensionPageLimits().claimTtlMillis + 1
        val expired = manager.claim(started.launch.token) as ExtensionPageClaimResult.Rejected
        assertEquals(ExtensionPageFailureReason.SESSION_EXPIRED, expired.reason)
    }

    @Test
    fun pendingLaunchCountIsBounded() {
        val extension = fixture.install()
        val manager = fixture.manager(
            limits = ExtensionPageLimits(maxPendingLaunches = 1, maxActiveSessions = 1),
        )
        assertTrue(manager.open(pageRequest(extension.id)) is ExtensionPageOpenResult.Started)
        val rejected = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.SESSION_LIMIT, rejected.reason)
    }

    @Test
    fun externalCrossExtensionAndEncodedUrlsAreBlocked() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val (launch, handle) = openAndClaim(manager, extension.id)
        val blocked = listOf(
            "https://example.invalid/popup.html",
            "https://${"b".repeat(32)}${ExtensionPageUrl.SYNTHETIC_SUFFIX}/popup.html",
            ExtensionPageUrl.startUrl(extension.id, "assets/popup.js").replace("assets/popup.js", "assets%2Fpopup.js"),
            "file:///data/data/dev.cem.probe/files/popup.html",
            "data:text/html,<script>alert(1)</script>",
            "about:blank",
        )
        for (url in blocked) {
            val rejected = manager.load(handle, url) as ExtensionPageLoadResult.Rejected
            assertEquals("expected navigation block for $url", ExtensionPageFailureReason.NAVIGATION_BLOCKED, rejected.reason)
            assertFalse(manager.navigationAllowed(handle, url).allowed)
        }
        assertTrue(manager.navigationAllowed(handle, launch.startUrl).allowed)
    }

    @Test
    fun disablingInstallationRevokesActiveSession() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val (launch, handle) = openAndClaim(manager, extension.id)
        assertTrue(manager.load(handle, launch.startUrl) is ExtensionPageLoadResult.Loaded)

        fixture.setEnabled(extension.id, false)
        val changed = manager.load(handle, launch.startUrl) as ExtensionPageLoadResult.Rejected
        assertEquals(ExtensionPageFailureReason.INSTALLATION_CHANGED, changed.reason)

        val invalid = manager.load(handle, launch.startUrl) as ExtensionPageLoadResult.Rejected
        assertEquals(ExtensionPageFailureReason.INVALID_SESSION, invalid.reason)
    }

    @Test
    fun reEnablingInstallationStillInvalidatesOldGeneration() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val (launch, handle) = openAndClaim(manager, extension.id)

        fixture.setEnabled(extension.id, false)
        fixture.setEnabled(extension.id, true)
        val changed = manager.load(handle, launch.startUrl) as ExtensionPageLoadResult.Rejected
        assertEquals(ExtensionPageFailureReason.INSTALLATION_CHANGED, changed.reason)
    }

    @Test
    fun updateRotatesGenerationAndRevokesSession() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val (launch, handle) = openAndClaim(manager, extension.id)

        fixture.update(
            extension.id,
            pageManifest(version = "2.0"),
            mapOf("popup.html" to "<html>updated</html>".toByteArray()),
        )
        val changed = manager.load(handle, launch.startUrl) as ExtensionPageLoadResult.Rejected
        assertEquals(ExtensionPageFailureReason.INSTALLATION_CHANGED, changed.reason)
    }

    @Test
    fun missingDeclaredPageIsReportedBeforeSessionCreation() {
        val extension = fixture.install(files = mapOf("other.html" to "<html/>".toByteArray()))
        val rejected = fixture.manager().open(pageRequest(extension.id)) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.RESOURCE_MISSING, rejected.reason)
    }

    @Test
    fun oversizedDeclaredPageIsRejected() {
        val manager = fixture.manager(
            limits = ExtensionPageLimits(maxDocumentBytes = 8, maxResourceBytes = 8),
        )
        val extension = fixture.install(files = mapOf("popup.html" to "<html>too large</html>".toByteArray()))
        val rejected = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.RESOURCE_TOO_LARGE, rejected.reason)
    }

    @Test
    fun pageNotDeclaredIsExplicit() {
        val extension = fixture.install(manifest = pageManifest(popup = null))
        val manager = fixture.manager()
        val popup = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.PAGE_NOT_DECLARED, popup.reason)
        val options = manager.open(
            pageRequest(extension.id, ExtensionPageKind.OPTIONS),
        ) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.PAGE_NOT_DECLARED, options.reason)
    }

    @Test
    fun optionsPageLoadsWithTabPresentation() {
        val extension = fixture.install(
            manifest = pageManifest(popup = null, optionsUiPage = "options.html", openInTab = true),
        )
        val manager = fixture.manager()
        val (launch, handle) = openAndClaim(manager, extension.id, ExtensionPageKind.OPTIONS)
        assertEquals(ExtensionPagePresentation.TAB, launch.presentation)
        assertEquals("options.html", launch.pagePath)
        val loaded = manager.load(handle, launch.startUrl) as ExtensionPageLoadResult.Loaded
        assertEquals(PAGE_OPTIONS_HTML, String(loaded.bytes, Charsets.UTF_8))
    }

    @Test
    fun availabilityReportsDeclarationsWithoutCreatingASession() {
        val extension = fixture.install(manifest = pageManifest(popup = "popup.html", optionsUiPage = "options.html"))
        val manager = fixture.manager()
        val found = manager.availability(extension.id, PAGE_TEST_PROFILE) as ExtensionPageAvailabilityResult.Found
        assertEquals("Page Fixture", found.availability.displayName)
        assertTrue(found.availability.popup is ExtensionPageDeclarationResult.Declared)
        assertTrue(found.availability.options is ExtensionPageDeclarationResult.Declared)
        assertEquals(0, manager.diagnostics().activeSessions)
        assertEquals(0, manager.diagnostics().pendingLaunches)

        fixture.setEnabled(extension.id, false)
        val rejected = manager.availability(extension.id, PAGE_TEST_PROFILE) as ExtensionPageAvailabilityResult.Rejected
        assertEquals(ExtensionPageFailureReason.DISABLED, rejected.reason)
    }

    @Test
    fun openPageNeverChangesPermissionGrants() {
        val extension = fixture.install(manifest = pageManifest(permissions = listOf("storage")))
        val before = fixture.lookup(extension.id)!!.grantedPermissions
        val manager = fixture.manager()
        val (launch, handle) = openAndClaim(manager, extension.id)
        assertTrue(manager.load(handle, launch.startUrl) is ExtensionPageLoadResult.Loaded)
        val after = fixture.lookup(extension.id)!!
        assertEquals(before, after.grantedPermissions)
        assertEquals(extension.identity, after.identity)
    }

    @Test
    fun revokeExtensionClosesPendingAndActiveSessions() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val started = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Started
        val claimed = manager.claim(started.launch.token) as ExtensionPageClaimResult.Claimed
        val second = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Started

        assertEquals(2, manager.revokeExtension(extension.id))
        assertEquals(0, manager.diagnostics().activeSessions)
        assertEquals(0, manager.diagnostics().pendingLaunches)
        assertTrue(manager.load(claimed.handle, started.launch.startUrl) is ExtensionPageLoadResult.Rejected)
        assertTrue(manager.claim(second.launch.token) is ExtensionPageClaimResult.Rejected)
    }

    @Test
    fun pageHostIsDisabledByDefault() {
        val extension = fixture.install()
        val manager = fixture.manager(policy = ExtensionPageHostPolicy.disabled)
        val open = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.PAGE_HOST_DISABLED, open.reason)
        val availability = manager.availability(
            extension.id,
            PAGE_TEST_PROFILE,
        ) as ExtensionPageAvailabilityResult.Rejected
        assertEquals(ExtensionPageFailureReason.PAGE_HOST_DISABLED, availability.reason)
        assertFalse(manager.diagnostics().pageHostEnabled)
    }

    @Test
    fun fixtureAllowlistEnablesOnlyListedExtensions() {
        val allowed = fixture.install()
        val other = fixture.install(manifest = pageManifest(version = "2.0"))
        val manager = fixture.manager(policy = ExtensionPageHostPolicy.fixtures(allowed.id))
        assertTrue(manager.diagnostics().pageHostEnabled)
        assertTrue(manager.open(pageRequest(allowed.id)) is ExtensionPageOpenResult.Started)
        val rejected = manager.open(pageRequest(other.id)) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.PAGE_HOST_DISABLED, rejected.reason)
    }

    @Test
    fun forcedRevocationNotifiesObserverAndDropsSession() {
        val extension = fixture.install()
        val manager = fixture.manager(policy = ExtensionPageHostPolicy.productionStaticPages)
        val (launch, handle) = openAndClaim(manager, extension.id)
        assertFalse(launch.info.javaScriptEnabled)
        val reasons = mutableListOf<ExtensionPageFailureReason>()
        assertTrue(manager.observe(handle) { reasons += it })

        assertEquals(1, manager.revokeExtension(extension.id))
        assertEquals(listOf(ExtensionPageFailureReason.INSTALLATION_CHANGED), reasons)
        assertFalse(manager.isActive(handle))
        val rejected = manager.load(handle, launch.startUrl) as ExtensionPageLoadResult.Rejected
        assertEquals(ExtensionPageFailureReason.INVALID_SESSION, rejected.reason)
    }

    @Test
    fun validateRevokesChangedInstallationAndNotifiesObserver() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val (launch, handle) = openAndClaim(manager, extension.id)
        val reasons = mutableListOf<ExtensionPageFailureReason>()
        manager.observe(handle) { reasons += it }

        fixture.setEnabled(extension.id, false)
        assertEquals(ExtensionPageFailureReason.INSTALLATION_CHANGED, manager.validate(handle))
        assertEquals(listOf(ExtensionPageFailureReason.INSTALLATION_CHANGED), reasons)
        assertFalse(manager.isActive(handle))
        val rejected = manager.load(handle, launch.startUrl) as ExtensionPageLoadResult.Rejected
        assertEquals(ExtensionPageFailureReason.INVALID_SESSION, rejected.reason)
    }

    @Test
    fun closingManagerNotifiesActiveObservers() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val (_, handle) = openAndClaim(manager, extension.id)
        val reasons = mutableListOf<ExtensionPageFailureReason>()
        manager.observe(handle) { reasons += it }

        manager.close()
        assertEquals(listOf(ExtensionPageFailureReason.INVALID_SESSION), reasons)
    }

    @Test
    fun normalHostCloseDoesNotNotifyObserver() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val (_, handle) = openAndClaim(manager, extension.id)
        val reasons = mutableListOf<ExtensionPageFailureReason>()
        manager.observe(handle) { reasons += it }

        assertTrue(manager.close(handle))
        assertTrue(reasons.isEmpty())
    }

    @Test
    fun pageSessionCarriesExplicitCapabilityGates() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val (launch, _) = openAndClaim(manager, extension.id)
        assertFalse(launch.capabilities.isAvailable(ExtensionPageCapabilities.PRIVILEGED_API))
        assertFalse(launch.capabilities.isAvailable(ExtensionPageCapabilities.PERSISTENT_STORAGE))
        assertFalse(launch.capabilities.isAvailable(ExtensionPageCapabilities.TRUSTED_EXECUTION_LEASE))
        assertFalse(launch.capabilities.isAvailable(ExtensionPageCapabilities.WEBRTC))
        assertFalse(launch.capabilities.isAvailable(ExtensionPageCapabilities.NON_URLLOADER_NETWORK))
        assertEquals(
            CapabilityStatus.EXPERIMENTAL,
            launch.capabilities.status(ExtensionPageCapabilities.THIRD_PARTY_PAGES),
        )
        assertTrue(launch.capabilities.unavailable().any { it.id == ExtensionPageCapabilities.NETWORK })
    }

    @Test
    fun replacingHostManagerDestroysPagesFromTheOldManager() {
        val extension = fixture.install()
        val first = fixture.manager()
        val (_, handle) = openAndClaim(first, extension.id)
        val reasons = mutableListOf<ExtensionPageFailureReason>()
        first.observe(handle) { reasons += it }

        ExtensionPageHost.install(first)
        try {
            ExtensionPageHost.install(fixture.manager())
            assertEquals(listOf(ExtensionPageFailureReason.INVALID_SESSION), reasons)
            assertFalse(first.isActive(handle))
        } finally {
            ExtensionPageHost.uninstall()
        }
    }

    @Test
    fun uninstallingHostManagerDestroysPages() {
        val extension = fixture.install()
        val manager = fixture.manager()
        val (_, handle) = openAndClaim(manager, extension.id)
        val reasons = mutableListOf<ExtensionPageFailureReason>()
        manager.observe(handle) { reasons += it }

        ExtensionPageHost.install(manager)
        ExtensionPageHost.uninstall()
        assertEquals(listOf(ExtensionPageFailureReason.INVALID_SESSION), reasons)
        assertFalse(manager.isActive(handle))
    }

    @Test
    fun closedManagerRejectsFurtherWork() {
        val extension = fixture.install()
        val manager = fixture.manager()
        manager.close()
        val rejected = manager.open(pageRequest(extension.id)) as ExtensionPageOpenResult.Rejected
        assertEquals(ExtensionPageFailureReason.INVALID_REQUEST, rejected.reason)
    }
}
