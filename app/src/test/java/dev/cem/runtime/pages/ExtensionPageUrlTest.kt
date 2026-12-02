package dev.cem.runtime.pages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExtensionPageUrlTest {
    private val id = "a".repeat(32)
    private val host = "$id${ExtensionPageUrl.SYNTHETIC_SUFFIX}"

    @Test
    fun startUrlUsesPrivateSyntheticHost() {
        assertEquals("https://$host/pages/popup.html", ExtensionPageUrl.startUrl(id, "pages/popup.html"))
    }

    @Test
    fun parsesSameOriginResource() {
        assertEquals(
            "assets/app.js",
            ExtensionPageUrl.parse("https://$host/assets/app.js", id),
        )
    }

    @Test
    fun queryAndFragmentDoNotSelectAnotherFile() {
        assertEquals(
            "popup.html",
            ExtensionPageUrl.parse("https://$host/popup.html?tab=1#section", id),
        )
    }

    @Test
    fun rejectsOtherOriginsAndSchemes() {
        val rejected = listOf(
            "http://$host/popup.html",
            "https://${"b".repeat(32)}${ExtensionPageUrl.SYNTHETIC_SUFFIX}/popup.html",
            "https://$host:443/popup.html",
            "https://user@$host/popup.html",
            "https://${host}.example/popup.html",
            "file:///data/popup.html",
            "data:text/html,<script>",
            "about:blank",
            "https://$host/",
            "https://$host",
        )
        for (url in rejected) {
            assertNull("expected rejection for $url", ExtensionPageUrl.parse(url, id))
        }
    }

    @Test
    fun rejectsEncodedTraversalAndSeparators() {
        val rejected = listOf(
            "https://$host/%2e%2e/popup.html",
            "https://$host/assets%2Fpopup.html",
            "https://$host/../popup.html",
            "https://$host/assets/../popup.html",
            "https://$host/assets\\popup.html",
            "https://$host//popup.html",
            "https://$host/assets//popup.html",
        )
        for (url in rejected) {
            assertNull("expected rejection for $url", ExtensionPageUrl.parse(url, id))
        }
    }
}
