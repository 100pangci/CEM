package dev.cem.runtime.locale

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageCatalogTest {
    private fun parse(json: String): MessageCatalog? =
        MessageCatalog.parse(json.toByteArray(Charsets.UTF_8))

    @Test
    fun parsesMessagesAndPlaceholdersCaseInsensitively() {
        val catalog = checkNotNull(
            parse(
                """
                {
                  "Hello": {"message": "Hello ${'$'}1"},
                  "named": {
                    "message": "${'$'}NAME${'$'}",
                    "placeholders": {"NAME": {"content": "${'$'}1"}}
                  },
                  "ignored": {"message": "x", "placeholders": {"bad": {}}}
                }
                """.trimIndent(),
            ),
        )

        assertEquals("Hello $1", catalog.find("hello")?.message)
        assertEquals("Hello $1", catalog.find("HELLO")?.message)
        assertEquals(mapOf("name" to "$1"), catalog.find("named")?.placeholders)
        assertNull(catalog.find("ignored"))
        assertNull(catalog.find("missing"))
    }

    @Test
    fun formatsNumberedAndNamedSubstitutions() {
        val numbered = LocalizedMessage("Hello $1 and $2")
        assertEquals("Hello Bob and Ann", MessageFormatter.format(numbered, listOf("Bob", "Ann"), false))
        assertEquals("Hello Bob and \$2", MessageFormatter.format(numbered, listOf("Bob"), false))

        val named = LocalizedMessage(
            "Hello \$NAME\$",
            mapOf("name" to "\$1"),
        )
        assertEquals("Hello Bob", MessageFormatter.format(named, listOf("Bob"), false))
        // Chromium expands $NAME$ into its content ($1) while loading the bundle; a missing
        // substitution keeps the literal $1 instead of re-exposing the placeholder name.
        assertEquals("Hello \$1", MessageFormatter.format(named, emptyList(), false))
    }

    @Test
    fun dollarEscapingAndLiteralTextAreStable() {
        val message = LocalizedMessage("cost \$5 or \$\$5")
        assertEquals("cost \$5 or \$5", MessageFormatter.format(message, emptyList(), false))
    }

    @Test
    fun escapeLtEscapesOnlyMessageLiteralsNotSubstitutions() {
        val message = LocalizedMessage("a < b: $1")
        assertEquals(
            "a &lt; b: <unsafe>",
            MessageFormatter.format(message, listOf("<unsafe>"), escapeLt = true),
        )
        assertEquals(
            "a < b: <unsafe>",
            MessageFormatter.format(message, listOf("<unsafe>"), escapeLt = false),
        )

        val placeholder = LocalizedMessage("intro: <\$VALUE\$>", mapOf("value" to "<b>"))
        assertEquals(
            "intro: &lt;<b>>",
            MessageFormatter.format(placeholder, emptyList(), escapeLt = true),
        )
    }

    @Test
    fun rejectsMalformedCatalogs() {
        assertNull(parse("not json"))
        assertNull(parse("[]"))
        assertNull(MessageCatalog.parse(byteArrayOf(0xFF.toByte())))
        assertNull(MessageCatalog.parse(ByteArray((MessageCatalog.MAX_BYTES + 1).toInt())))
    }

    @Test
    fun laterCaseInsensitiveDuplicatesWinAndInvalidEntriesAreSkipped() {
        val catalog = checkNotNull(
            parse(
                """
                {
                  "name": {"message": "first"},
                  "NAME": {"message": "second"},
                  "badType": {"message": 7},
                  "badPlaceholders": {"message": "x", "placeholders": {"A": {"content": 1}}}
                }
                """.trimIndent(),
            ),
        )
        assertEquals("second", catalog.find("Name")?.message)
        assertNull(catalog.find("badType"))
        assertNull(catalog.find("badPlaceholders"))
    }
}
