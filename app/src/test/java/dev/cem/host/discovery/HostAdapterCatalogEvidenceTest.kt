package dev.cem.host.discovery

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Cross-language drift guard: the Kotlin catalog must match the committed offline-audit evidence.
 * The Python tool is the producer; this test consumes only its sanitized JSON, never an APK.
 */
class HostAdapterCatalogEvidenceTest {
    private val repoRoot = File(requireNotNull(System.getProperty("cem.repoRoot")) { "cem.repoRoot missing" })

    private fun evidence(versionCode: Long): JsonObject {
        val suffix = when (versionCode) {
            812704204L -> "42"
            812710704L -> "107"
            else -> error("unexpected version code $versionCode")
        }
        val file = File(repoRoot, "docs/evidence/phase31-chrome-adapter-$suffix.json")
        assertTrue("missing ${file.path}", file.isFile)
        return Json.parseToJsonElement(file.readText()).jsonObject
    }

    private fun MenuAnchorProfile.asMap(): Map<String, String> = mapOf(
        "activity" to activity,
        "tab" to tab,
        "tabProvider" to tabProvider,
        "propertyModel" to propertyModel,
        "gurl" to gurl,
        "tabUrl" to tabUrl,
        "gurlCanonical" to gurlCanonical,
        "helper" to helper,
        "keySet" to keySet,
        "listItem" to listItem,
        "theme" to theme,
        "delegateBase" to delegateBase,
        "modelList" to modelList,
        "delegateCreate" to delegateCreate,
        "menuAction" to menuAction,
        "menuActionParam" to menuActionParam,
        "buildBase" to buildBase,
        "buildBaseReturn" to buildBaseReturn,
        "buildModel" to buildModel,
        "buildList" to buildList,
        "createStandardItem" to createStandardItem,
        "setObject" to setObject,
        "providerGet" to providerGet,
        "tabIsIncognito" to tabIsIncognito,
        "listSize" to listSize,
        "listGet" to listGet,
        "listAdd" to listAdd,
        "themeField" to themeField,
        "tabProviderField" to tabProviderField,
        "contextField" to contextField,
        "modelDataField" to modelDataField,
        "itemTypeField" to itemTypeField,
        "itemModelField" to itemModelField,
        "idKeyField" to idKeyField,
        "titleKeyField" to titleKeyField,
        "iconKeyField" to iconKeyField,
    )

    @Test
    fun catalogProfilesMatchCommittedEvidence() {
        assertEquals(2, HostAdapterCatalog.profiles.size)
        for (profile in HostAdapterCatalog.profiles) {
            val root = evidence(profile.target.versionCode)
            assertEquals("1.0", root.getValue("schema_version").jsonPrimitive.content)
            assertEquals("chrome_adapter.py", root.getValue("tool").jsonObject.getValue("name").jsonPrimitive.content)
            val builds = root.getValue("builds").jsonArray
            assertEquals(1, builds.size)
            val build = builds[0].jsonObject
            val identity = build.getValue("identity").jsonObject
            assertEquals(profile.target.versionName, identity.getValue("version_name").jsonPrimitive.content)
            assertEquals(profile.target.versionCode, identity.getValue("version_code").jsonPrimitive.content.toLong())
            val signers = identity.getValue("signers").jsonArray
            assertEquals(1, signers.size)
            assertEquals(HostAdapterCatalog.SIGNER_SHA256, signers[0].jsonPrimitive.content)

            val menu = build.getValue("menu").jsonObject
            assertEquals("resolved", menu.getValue("status").jsonPrimitive.content)
            val menuProfile = menu.getValue("profile").jsonObject
            for ((key, expected) in profile.menu.asMap()) {
                val actual = menuProfile.getValue(key).jsonPrimitive.content
                assertEquals("menu.$key for ${profile.profileId}", expected, actual)
            }

            val host = build.getValue("host").jsonObject
            assertEquals("resolved", host.getValue("status").jsonPrimitive.content)
            val hostProfile = host.getValue("profile").jsonObject
            assertEquals(
                "host.hostIdClass for ${profile.profileId}",
                profile.host.hostIdClass,
                hostProfile.getValue("hostIdClass").jsonPrimitive.content,
            )
            assertEquals(
                "host.tabDestroy for ${profile.profileId}",
                profile.host.tabDestroy.name,
                hostProfile.getValue("tabDestroy").jsonPrimitive.content,
            )
            assertEquals(
                "adapter evidence for ${profile.profileId}",
                profile.evidence.name,
                build.getValue("adapterEvidence").jsonPrimitive.content,
            )
        }
    }
}
