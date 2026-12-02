package dev.cem.runtime.install

import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExtensionDisplayMetadataTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun usesChineseChromeDirectoryAndFallsBackPerMessage() {
        val manifest = manifest("__MSG_name__", "__MSG_description__")
        val files = mapOf(
            "_locales/zh_CN/messages.json" to """{"Name":{"message":"示例扩展"}}""",
            "_locales/en/messages.json" to """{"name":{"message":"Example"},"description":{"message":"Extension description"}}""",
        )
        assertEquals(
            ExtensionDisplayMetadata("示例扩展", "Extension description"),
            resolve(manifest, files, Locale.forLanguageTag("zh-Hans-CN")),
        )
    }

    @Test fun supportsMixedCaseKeysEmbeddedTokensAndStaticPlaceholders() {
        val manifest = manifest("__MSG_extName__", "By __MSG_PRODUCT__: __MSG_extDescription__")
        val files = mapOf(
            "_locales/en/messages.json" to """{
                "extname":{"message":"${'$'}Brand${'$'} Extension","placeholders":{"brand":{"content":"Fixture"}}},
                "product":{"message":"Fixture"},
                "extDescription":{"message":"Literal __MSG_PRODUCT__"}
            }""",
        )
        assertEquals(
            ExtensionDisplayMetadata("Fixture Extension", "By Fixture: Literal __MSG_PRODUCT__"),
            resolve(manifest, files, Locale.CANADA_FRENCH),
        )
    }

    @Test fun fallsBackThroughParentAndSkipsMalformedOrOversizedCatalogs() {
        val manifest = manifest("__MSG_name__", "Keep __MSG_unknown__ as written")
        val files = mapOf(
            "_locales/fr_CA/messages.json" to """{"name":{"message":"one"},"name":{"message":"two"}}""",
            "_locales/fr/messages.json" to """{"name":{"message":"Nom"}}""",
            "_locales/en/messages.json" to """{"unknown":{"message":"${"x".repeat(512 * 1024)}"}}""",
        )
        assertEquals(
            ExtensionDisplayMetadata("Nom", "Keep __MSG_unknown__ as written"),
            resolve(manifest, files, Locale.CANADA_FRENCH),
        )
    }

    @Test fun rejectsInvalidTextAndExpansionBeyondNameLimitWithoutBreakingInstall() {
        val manifest = manifest("__MSG_name__", "__MSG_description__")
        val files = mapOf(
            "_locales/fr/messages.json" to """{"name":{"message":"Unsafe\nName"},"description":{"message":42}}""",
            "_locales/en/messages.json" to """{
                "name":{"message":"${'$'}p${'$'}${'$'}p${'$'}","placeholders":{"p":{"content":"${"x".repeat(40)}"}}},
                "description":{"message":"Fallback"}
            }""",
        )
        assertEquals(
            ExtensionDisplayMetadata("__MSG_name__", "Fallback"),
            resolve(manifest, files, Locale.FRANCE),
        )
        assertEquals("__MSG_name__", resolve(manifest("__MSG_name__", "Plain", "../en"), files, Locale.ENGLISH).name)
    }

    @Test fun plainDescriptionMustAlsoBeSafeToRender() {
        val raw = manifest("Literal name", "Unsafe\\u202Edescription")
        assertEquals(ExtensionDisplayMetadata("Literal name", null), resolve(raw, emptyMap(), Locale.ENGLISH))
    }

    @Test fun sameStagedAndReopenedSnapshotResolvesWithoutRewritingManifestOrGrants() {
        val root = folder.newFolder().toPath()
        val store = InstallationStore(root)
        val manifest = manifest("__MSG_extName__", "Literal description")
        val files = mapOf(
            "manifest.json" to manifest.toString().toByteArray(),
            "_locales/en/messages.json" to """{"extName":{"message":"A localized extension"}}""".toByteArray(),
        )
        val prepared = store.prepareZip(zipOf(files).inputStream())
        val preview = ExtensionDisplayMetadata.resolve(prepared.compatibility.rawManifest, prepared.resources, Locale.ENGLISH)
        val installed = store.installPrepared(prepared, setOf("storage"), null)
        val reopened = InstallationStore(root).get(installed.id)
        assertEquals("A localized extension", preview.name)
        assertEquals(preview, ExtensionDisplayMetadata.resolve(reopened.manifestJson, reopened.resources, Locale.ENGLISH))
        assertEquals("__MSG_extName__", reopened.manifest.name)
        assertEquals(manifest, reopened.manifestJson)
        assertEquals(setOf("storage"), reopened.grantedPermissions)
        assertFalse(reopened.enabled)
        assertTrue(files.getValue("manifest.json").contentEquals(reopened.resources.read("manifest.json")))
    }

    private fun manifest(name: String, description: String, defaultLocale: String = "en"): JsonObject =
        Json.parseToJsonElement("""{
            "manifest_version":3,"name":"$name","description":"$description","default_locale":"$defaultLocale",
            "version":"1.0","permissions":["storage"]
        }""") as JsonObject

    private fun resolve(manifest: JsonObject, files: Map<String, String>, locale: Locale) =
        ExtensionDisplayMetadata.resolve(manifest, MemoryResourceSnapshot(files.mapValues { it.value.toByteArray() }, InstallLimits()), locale)
}
