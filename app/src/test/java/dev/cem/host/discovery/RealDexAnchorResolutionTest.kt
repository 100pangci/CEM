package dev.cem.host.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Optional integration check against a real signed Chrome split set, when one was placed under
 * `artifacts/phase41-play.kUviN7/` (gitignored, never shipped). The test is skipped otherwise.
 *
 * It proves the Kotlin engine and the independent Python audit agree on the unknown-build path:
 * no catalog, structural + bytecode rules only, every anchor resolved.
 */
class RealDexAnchorResolutionTest {
    private fun apkDirectory(): File? {
        var current: File? = File(".").absoluteFile
        repeat(6) {
            val candidate = current?.resolve("artifacts/phase41-play.kUviN7")
            if (candidate != null && candidate.resolve("base.apk").isFile &&
                candidate.resolve("split_chrome.apk").isFile
            ) {
                return candidate
            }
            current = current?.parentFile
        }
        return null
    }

    @Test
    fun resolvesEveryAnchorFromTheRealBuildWithoutACatalog() {
        val directory = apkDirectory()
        assumeTrue("real Chrome split set not present", directory != null)
        val apks = listOf(
            File(directory, "base.apk"),
            File(directory, "split_chrome.apk"),
        )
        val graph = DexClassGraph.load(apks)
        assertTrue("DEX graph", graph != null)

        val set = AnchorResolver.resolve(requireNotNull(graph))
        val failed = set.bindings.values.filter { it.failure != AnchorFailure.NONE }
        assertEquals(
            failed.joinToString("\n") { "${it.id.wireName} ${it.failure} ${it.className} ${it.detail}" },
            0,
            failed.size,
        )
        assertEquals(AnchorId.entries.size, set.resolved.size)

        // Menu key holder from its stable <clinit> constants, not from an audited name.
        assertEquals("sx0", set[AnchorId.MENU_KEY_SET].className)
        assertEquals("a", set[AnchorId.MENU_ID_KEY].memberName)
        assertEquals("b", set[AnchorId.MENU_TITLE_KEY].memberName)
        assertEquals("l", set[AnchorId.MENU_ICON_KEY].memberName)
        assertEquals("MENU_ITEM_ID", graph.staticFieldConstants("sx0")["a"])
        assertEquals("TITLE", graph.staticFieldConstants("sx0")["b"])
        assertEquals("ICON", graph.staticFieldConstants("sx0")["l"])

        // Checked-spec URL accessor from body behavior (reads the spec field, calls isEmpty).
        assertEquals("k", set[AnchorId.GURL_CANONICAL].memberName)

        // Host identity and executor.
        assertEquals("wsb", ClassGraph.dotted(set[AnchorId.FRAME_HOST_ID].returnDescriptor!!))
        assertEquals("executeJavaScriptInIsolatedWorld", set[AnchorId.FRAME_EXECUTE_ISOLATED].memberName)
        assertEquals("BOOL_TO_INT", set[AnchorId.TAB_DESTROY].detail)
    }
}
