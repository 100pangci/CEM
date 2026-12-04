package dev.cem.runtime.pages

import dev.cem.contract.CapabilityStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionPageSecurityPolicyTest {
    @Test
    fun webViewSettingsFailClosed() {
        val settings = ExtensionPageSecurityPolicy.webViewSettings
        assertFalse(settings.javaScriptEnabled)
        assertTrue(settings.blockNetworkLoads)
        assertFalse(settings.domStorageEnabled)
        assertFalse(settings.databaseEnabled)
        assertFalse(settings.allowFileAccess)
        assertFalse(settings.allowContentAccess)
        assertFalse(settings.allowFileAccessFromFileURLs)
        assertFalse(settings.allowUniversalAccessFromFileURLs)
        assertFalse(settings.javaScriptCanOpenWindowsAutomatically)
        assertFalse(settings.supportMultipleWindows)
        assertFalse(settings.geolocationEnabled)
        assertFalse(settings.saveFormData)
        assertFalse(settings.webContentsDebuggingEnabled)
        assertEquals(0, settings.javascriptInterfaces)
    }

    @Test
    fun insecureSettingsCannotBeConstructed() {
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionPageWebViewSettings(blockNetworkLoads = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionPageWebViewSettings(domStorageEnabled = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionPageWebViewSettings(allowFileAccess = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionPageWebViewSettings(supportMultipleWindows = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionPageWebViewSettings(javascriptInterfaces = 1)
        }
    }

    @Test
    fun cspBlocksPrivilegedAndRemoteExecution() {
        val csp = ExtensionPageSecurityPolicy.CONTENT_SECURITY_POLICY
        assertTrue(csp.contains("default-src 'none'"))
        assertTrue(csp.contains("script-src 'self'"))
        assertTrue(csp.contains("connect-src 'none'"))
        assertTrue(csp.contains("worker-src 'none'"))
        assertTrue(csp.contains("frame-src 'none'"))
        assertTrue(csp.contains("object-src 'none'"))
        assertTrue(csp.contains("form-action 'none'"))
        assertTrue(csp.contains("base-uri 'none'"))
        assertFalse(csp.contains("unsafe-eval"))
        val scriptDirective = csp.split(';').first { it.trim().startsWith("script-src") }
        assertTrue(scriptDirective.contains("'self'"))
        assertFalse(scriptDirective.contains("unsafe-inline"))
    }

    @Test
    fun productionStaticPolicyDisablesScriptsInWebViewAndCsp() {
        assertFalse(ExtensionPageSecurityPolicy.settingsForPage(javaScriptEnabled = false).javaScriptEnabled)
        val csp = ExtensionPageSecurityPolicy.STATIC_CONTENT_SECURITY_POLICY
        val scriptDirective = csp.split(';').first { it.trim().startsWith("script-src") }
        assertEquals("script-src 'none'", scriptDirective.trim())
        assertTrue(csp.contains("connect-src 'none'"))
        assertTrue(csp.contains("worker-src 'none'"))
        assertTrue(csp.contains("frame-src 'none'"))
        assertTrue(csp.contains("object-src 'none'"))
    }

    @Test
    fun scriptExecutionTrustIsSeparateAndCannotBeInheritedByAnAllowAllPolicy() {
        val first = "a".repeat(32)
        val second = "b".repeat(32)
        val production = ExtensionPageHostPolicy.productionStaticPages
        assertTrue(production.allows(first))
        assertFalse(production.allowsScriptExecution(first))

        assertThrows(IllegalArgumentException::class.java) {
            ExtensionPageHostPolicy(
                allowAllInstalledExtensions = true,
                scriptExecutionExtensionIds = setOf(first),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionPageHostPolicy(
                allowedExtensionIds = setOf(first),
                scriptExecutionExtensionIds = setOf(second),
            )
        }

        val scoped = ExtensionPageHostPolicy(
            allowedExtensionIds = setOf(first, second),
            scriptExecutionExtensionIds = setOf(first),
        )
        assertTrue(scoped.allowsScriptExecution(first))
        assertFalse(scoped.allowsScriptExecution(second))
    }

    @Test
    fun hostAndScriptAllowlistsAreDefensiveSnapshots() {
        val first = "a".repeat(32)
        val second = "b".repeat(32)
        val allowedIds = mutableSetOf(first, second)
        val scriptIds = mutableSetOf(first)
        val policy = ExtensionPageHostPolicy(
            allowedExtensionIds = allowedIds,
            scriptExecutionExtensionIds = scriptIds,
        )

        allowedIds.clear()
        scriptIds.clear()
        scriptIds += second

        assertTrue(policy.allows(first))
        assertTrue(policy.allows(second))
        assertTrue(policy.allowsScriptExecution(first))
        assertFalse(policy.allowsScriptExecution(second))
    }

    @Test
    fun responseHeadersAreDefensive() {
        val headers = ExtensionPageSecurityPolicy.responseHeaders()
        assertEquals(
            ExtensionPageSecurityPolicy.STATIC_CONTENT_SECURITY_POLICY,
            headers["Content-Security-Policy"],
        )
        assertEquals("nosniff", headers["X-Content-Type-Options"])
        assertEquals("no-referrer", headers["Referrer-Policy"])
        assertEquals("no-store", headers["Cache-Control"])
        assertEquals("same-origin", headers["Cross-Origin-Resource-Policy"])
        assertEquals("DENY", headers["X-Frame-Options"])
    }

    @Test
    fun pageCapabilitiesExplicitlyGateUnavailableFeatures() {
        val capabilities = ExtensionPageCapabilities.current
        assertEquals(CapabilityStatus.EXPERIMENTAL, capabilities.status(ExtensionPageCapabilities.POPUP))
        assertEquals(CapabilityStatus.EXPERIMENTAL, capabilities.status(ExtensionPageCapabilities.OPTIONS))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.EXTENSION_ORIGIN))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.PRIVILEGED_API))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.TRUSTED_EXECUTION_LEASE))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.PERSISTENT_STORAGE))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.NETWORK))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.WORKER))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.EXTERNAL_NAVIGATION))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.WINDOW_OPEN))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.FILE_ACCESS))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.WEBRTC))
        assertFalse(capabilities.isAvailable(ExtensionPageCapabilities.NON_URLLOADER_NETWORK))
        assertEquals(
            CapabilityStatus.EXPERIMENTAL,
            capabilities.status(ExtensionPageCapabilities.THIRD_PARTY_PAGES),
        )
        val unavailable = capabilities.unavailable().map { it.id }.toSet()
        assertTrue(unavailable.contains(ExtensionPageCapabilities.PRIVILEGED_API))
        assertTrue(unavailable.contains(ExtensionPageCapabilities.NETWORK))
    }

    @Test
    fun mimeAndCharsetFollowPackageResources() {
        assertEquals("text/html", ExtensionPageSecurityPolicy.mimeFor("popup.html"))
        assertEquals("text/javascript", ExtensionPageSecurityPolicy.mimeFor("assets/app.js"))
        assertEquals("text/css", ExtensionPageSecurityPolicy.mimeFor("style.css"))
        assertEquals("image/png", ExtensionPageSecurityPolicy.mimeFor("icon.png"))
        assertEquals("application/octet-stream", ExtensionPageSecurityPolicy.mimeFor("binary.bin"))
        assertEquals("utf-8", ExtensionPageSecurityPolicy.charsetFor("text/html"))
        assertEquals("utf-8", ExtensionPageSecurityPolicy.charsetFor("application/json"))
        assertEquals(null, ExtensionPageSecurityPolicy.charsetFor("image/png"))
    }
}
