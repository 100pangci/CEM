package dev.cem.ui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsReportTest {

    @Test
    fun unattachedHostAndUnverifiedRuntimeAreExplicit() {
        val root = Json.parseToJsonElement(DiagnosticsReport.render(snapshot(host = null))).jsonObject

        assertEquals("cem.diagnostics/2", root["schema"]!!.jsonPrimitive.content)
        val host = root["host"]!!.jsonObject
        assertFalse(host["reported"]!!.jsonPrimitive.boolean)
        assertEquals("NOT_REPORTED", host["status"]!!.jsonPrimitive.content)

        val runtime = root["runtime"]!!.jsonObject
        assertEquals("LOCAL_OFFLINE_MV3_SUBSET", runtime["implementation"]!!.jsonPrimitive.content)
        assertEquals("UNVERIFIED", runtime["productionHostCapabilities"]!!.jsonPrimitive.content)
        assertEquals("UNVERIFIED", runtime["injectionTiming"]!!.jsonPrimitive.content)
        assertFalse(runtime["androidChromeExecution"]!!.jsonPrimitive.boolean)
        assertEquals(1, runtime["extensionCount"]!!.jsonPrimitive.int)
        assertEquals(1, runtime["enabledCount"]!!.jsonPrimitive.int)

        val chrome = root["chromeInstallation"]!!.jsonObject
        assertEquals("PackageManager", chrome["source"]!!.jsonPrimitive.content)
        assertTrue(chrome["visible"]!!.jsonPrimitive.boolean)
        assertFalse(chrome["meansCemAttached"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun observedHostAndAggregatedFactsArePreserved() {
        val host = DiagnosticHost(
            apiVersion = 102,
            chromeVersion = "158.0.8127.42",
            chromeVersionCode = 812704200L,
            split = "AVAILABLE",
            adapter = "CHROME_158",
            menu = "ARMED",
            lastError = "MENU_HOOK",
        )
        val root = Json.parseToJsonElement(
            DiagnosticsReport.render(snapshot(host, enabled = false)),
        ).jsonObject

        val hostJson = root["host"]!!.jsonObject
        assertTrue(hostJson["reported"]!!.jsonPrimitive.boolean)
        assertEquals(102, hostJson["apiVersion"]!!.jsonPrimitive.int)
        assertEquals("158.0.8127.42", hostJson["chromeVersion"]!!.jsonPrimitive.content)
        assertEquals(812704200L, hostJson["chromeVersionCode"]!!.jsonPrimitive.long)
        assertEquals("CHROME_158", hostJson["adapter"]!!.jsonPrimitive.content)
        assertEquals("MENU_HOOK", hostJson["lastError"]!!.jsonPrimitive.content)

        val runtime = root["runtime"]!!.jsonObject
        assertEquals(0, runtime["enabledCount"]!!.jsonPrimitive.int)
        assertEquals(1, runtime["manifestVersionCounts"]!!.jsonObject["3"]!!.jsonPrimitive.int)
        assertEquals(
            1,
            runtime["requestedPermissionCounts"]!!.jsonObject["storage"]!!.jsonPrimitive.int,
        )
        assertEquals(
            0,
            runtime["grantedPermissionCounts"]!!.jsonObject.size,
        )

        val device = root["device"]!!.jsonObject
        assertFalse(device.containsKey("manufacturer"))
        assertFalse(device.containsKey("model"))
        assertFalse(root.containsKey("extensions"))
    }

    @Test
    fun reportContainsNoExtensionSiteOrDeviceIdentifiers() {
        val report = DiagnosticsReport.render(snapshot(host = null))
        assertFalse(report.contains("token", ignoreCase = true))
        assertFalse(report.contains("content://", ignoreCase = true))
        assertFalse(report.contains("revision", ignoreCase = true))
        assertFalse(report.contains("secret-extension-id"))
        assertFalse(report.contains("Secret Extension"))
        assertFalse(report.contains("secret.example"))
        assertFalse(report.contains("Fixture"))
        assertFalse(report.contains("Test Manufacturer"))
    }

    private fun snapshot(
        host: DiagnosticHost?,
        enabled: Boolean = true,
    ): DiagnosticsSnapshot = DiagnosticsSnapshot(
        generatedAt = "2026-11-29T00:00:00Z",
        appPackage = "dev.cem.probe",
        appVersionName = "0.6.0",
        appVersionCode = 5L,
        debugBuild = true,
        androidRelease = "17",
        sdkInt = 37,
        abis = listOf("test-abi"),
        host = host,
        chrome = ChromeInstallInfo(
            packageName = CHROME_PACKAGE,
            visible = true,
            versionName = "158.0.8127.42",
            versionCode = 812704200L,
        ),
        extensions = listOf(
            DiagnosticExtensionSummary(
                manifestVersion = 3,
                enabled = enabled,
                requestedPermissions = setOf("storage"),
                grantedPermissions = if (enabled) setOf("storage") else emptySet(),
            ),
        ),
        lastError = null,
    )
}
