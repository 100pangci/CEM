package dev.cem.runtime.install

import dev.cem.runtime.install.crx.ChromeWebStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StoreReferenceTest {
    private val id = "aabbccddeeffgghhiijjkkllmmnnoopp"
    private val store = "https://chromewebstore.google.com"

    @Test fun onlyAnOfficialDetailPageCanPrefillTheBrowserDialog() {
        assertEquals(id, ChromeWebStore.detailPageId("$store/detail/sample/$id?hl=zh-CN"))
        assertNull(ChromeWebStore.detailPageId(id))
        assertNull(ChromeWebStore.detailPageId("$store/search?q=$id"))
        assertNull(ChromeWebStore.detailPageId("https://example.org/detail/$id"))
    }

    @Test fun onlyCanonicalIdOrExactHttpsDetailRoutesAreAccepted() {
        assertEquals(id, ChromeWebStore.parseReference(id))
        assertEquals(id, ChromeWebStore.parseReference("$store/detail/$id"))
        assertEquals(id, ChromeWebStore.parseReference("$store/detail/sample/$id?hl=zh-CN#details"))
        for (reference in listOf(
            "http://chromewebstore.google.com/detail/$id",
            "https://chromewebstore.google.com.example.org/detail/$id",
            "https://chromewebstore.google.com@example.org/detail/$id",
            "https://example.org@chromewebstore.google.com/detail/$id",
            "https://chromewebstore.google.com:443/detail/$id",
            "$store/search/$id",
            "$store/detail/$id/extra",
            "$store/detail?id=$id",
            "$store/detail/%61${id.drop(1)}",
            "$store/detail/$id" + "a",
        )) assertInstallFailure(InstallFailure.INVALID_ARGUMENT) { ChromeWebStore.parseReference(reference) }
    }
}
