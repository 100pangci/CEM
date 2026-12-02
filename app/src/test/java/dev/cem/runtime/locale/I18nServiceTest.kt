package dev.cem.runtime.locale

import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.InstallationRef
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class I18nServiceTest {
    private val installation = InstallationRef(
        ExtensionInstallation("abcdefghijklmnop", "installation-1"),
        3,
    )

    private fun extension(
        defaultLocale: String? = "en",
        resources: Map<String, String> = emptyMap(),
    ): LocalizedExtension {
        val manifest = buildJsonObject {
            put("version", "1.0")
            if (defaultLocale != null) put("default_locale", defaultLocale)
        }
        val bytes = resources.mapValues { it.value.toByteArray(Charsets.UTF_8) }
        return object : LocalizedExtension {
            override val installation: InstallationRef = this@I18nServiceTest.installation
            override val manifestJson: JsonObject = manifest
            override fun readExtensionResource(path: String, maxBytes: Long): ByteArray? =
                bytes[path]?.takeIf { it.size.toLong() <= maxBytes }
        }
    }

    private val english = extension(
        resources = mapOf(
            "_locales/en/messages.json" to """
                {
                  "hello": {"message": "Hello ${'$'}1"},
                  "named": {
                    "message": "${'$'}NAME${'$'}",
                    "placeholders": {"NAME": {"content": "${'$'}1"}}
                  },
                  "markup": {"message": "a < b"},
                  "value": {"message": "v ${'$'}1"}
                }
            """.trimIndent(),
        ),
    )

    private val french = extension(
        resources = mapOf(
            "_locales/fr/messages.json" to """{"hello": {"message": "Bonjour ${'$'}1"}}""",
        ),
    )

    @Test
    fun resolvesMessagesThroughTheLocaleFallbackChain() {
        val englishService = I18nService(Locale.forLanguageTag("en-US"))
        assertEquals("Hello Bob", englishService.getMessage(english, "hello", listOf("Bob")))
        assertEquals("Hello Bob", englishService.getMessage(english, "HELLO", listOf("Bob")))
        assertEquals("Bob", englishService.getMessage(english, "named", listOf("Bob")))
        assertEquals("", englishService.getMessage(english, "missing"))
        assertEquals("", englishService.getMessage(english, ""))

        val frenchService = I18nService(Locale.forLanguageTag("fr-FR"))
        assertEquals("Bonjour Bob", frenchService.getMessage(french, "hello", listOf("Bob")))
    }

    @Test
    fun escapeLtOnlyEscapesMessageText() {
        val service = I18nService(Locale.forLanguageTag("en-US"))
        assertEquals("a &lt; b", service.getMessage(english, "markup", escapeLt = true))
        assertEquals("v <x>", service.getMessage(english, "value", listOf("<x>"), escapeLt = true))
    }

    @Test
    fun predefinedMessagesAreComputedLocally() {
        val service = I18nService(Locale.forLanguageTag("en-US"))
        assertEquals(
            installation.installation.extensionId,
            service.getMessage(english, "@@extension_id"),
        )
        assertEquals("en_US", service.getMessage(english, "@@ui_locale"))
        assertEquals("ltr", service.getMessage(english, "@@bidi_dir"))
        assertEquals("rtl", service.getMessage(english, "@@bidi_reversed_dir"))
        assertEquals("left", service.getMessage(english, "@@bidi_start_edge"))
        assertEquals("right", service.getMessage(english, "@@bidi_end_edge"))

        val arabic = I18nService(Locale.forLanguageTag("ar"))
        assertEquals("rtl", arabic.getMessage(english, "@@bidi_dir"))
        assertEquals("right", arabic.getMessage(english, "@@bidi_start_edge"))
        assertEquals("ar", arabic.getMessage(english, "@@ui_locale"))
    }

    @Test
    fun languageAccessorsUseBcp47Tags() {
        val service = I18nService(
            Locale.forLanguageTag("en-US"),
            listOf(Locale.forLanguageTag("en-US"), Locale.forLanguageTag("fr")),
        )
        assertEquals("en-US", service.getUILanguage())
        assertEquals(listOf("en-US", "fr"), service.getAcceptLanguages())
    }

    @Test
    fun snapshotUsesTheMetadataShapeAndIncludesPredefinedMessages() {
        val service = I18nService(Locale.forLanguageTag("en-US"))
        val snapshot = checkNotNull(service.snapshot(english))
        assertEquals("en-US", snapshot["uiLanguage"]!!.jsonPrimitive.content)

        val messages = snapshot["messages"]!!.jsonObject
        assertEquals("Hello ${'$'}1", messages["hello"]!!.jsonObject["message"]!!.jsonPrimitive.content)
        assertEquals(
            "${'$'}1",
            messages["named"]!!.jsonObject["placeholders"]!!.jsonObject["name"]!!.jsonPrimitive.content,
        )
        assertEquals(
            installation.installation.extensionId,
            messages["@@extension_id"]!!.jsonObject["message"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "en_US",
            messages["@@ui_locale"]!!.jsonObject["message"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun snapshotIsOmittedInsteadOfTruncatedWhenItExceeds64KiB() {
        val huge = "x".repeat(65_500)
        val hugeCatalog = extension(
            resources = mapOf(
                "_locales/en/messages.json" to """{"huge": {"message": "$huge"}}""",
            ),
        )
        val service = I18nService(Locale.forLanguageTag("en-US"))
        assertNull(service.snapshot(hugeCatalog))
    }

    @Test
    fun missingCatalogsStillProducePredefinedLookups() {
        val plain = extension(resources = emptyMap())
        val service = I18nService(Locale.forLanguageTag("en-US"))
        assertEquals("", service.getMessage(plain, "hello"))
        val snapshot = checkNotNull(service.snapshot(plain))
        assertEquals(
            installation.installation.extensionId,
            snapshot["messages"]!!.jsonObject["@@extension_id"]!!.jsonObject["message"]!!.jsonPrimitive.content,
        )
    }
}
