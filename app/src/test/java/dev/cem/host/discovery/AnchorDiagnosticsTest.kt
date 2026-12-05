package dev.cem.host.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnchorDiagnosticsTest {
    private fun set(bindings: Map<AnchorId, AnchorBinding>): AnchorBindingSet = AnchorBindingSet(
        versionName = "159.0.1.1",
        versionCode = 159001001L,
        dexFingerprint = null,
        bindings = bindings,
        catalogBuild = false,
    )

    private fun resolved(id: AnchorId, candidates: Int = 1): AnchorBinding = AnchorBinding(
        id = id,
        domain = id.domain,
        evidence = BindingEvidence.STRUCTURAL_UNIQUE,
        failure = AnchorFailure.NONE,
        className = "c",
        memberName = "m",
        candidates = candidates,
    )

    private fun refused(id: AnchorId, failure: AnchorFailure = AnchorFailure.AMBIGUOUS): AnchorBinding = AnchorBinding(
        id = id,
        domain = id.domain,
        evidence = BindingEvidence.STRUCTURAL_AMBIGUOUS,
        failure = failure,
        className = "c",
        detail = "shaped",
    )

    @Test
    fun bindingsReportIsBoundedAndCarriesNoHostObjects() {
        val bindings = AnchorId.entries.associateWith { refused(it) }
        val text = AnchorDiagnostics.bindings(set(bindings))
        assertTrue(text.length <= AnchorDiagnostics.MAX_CHARS)
        assertTrue(text.startsWith("resolver="))
        assertTrue(text.contains("${AnchorId.MENU_KEY_SET.wireName}=STRUCTURAL_AMBIGUOUS/AMBIGUOUS/1"))
        // Host class names and member identifiers are never part of the report.
        for (binding in bindings.values) {
            assertTrue(!text.contains("=${binding.className}\n"))
            assertTrue(!text.contains("=${binding.memberName}\n"))
        }
    }

    @Test
    fun oversizedReportsListEveryRefusedAnchorBeforeTruncating() {
        // A worst case: every anchor refused. Failures must survive any truncation.
        val bindings = AnchorId.entries.associateWith { refused(it) }
        val lines = AnchorDiagnostics.bindings(set(bindings)).lineSequence().toList()
        val refusedLines = lines.filter { it.contains("/AMBIGUOUS/") }
        assertTrue(lines.size <= AnchorDiagnostics.MAX_CHARS)
        if (lines.any { it.startsWith("truncated=") }) {
            assertEquals(AnchorId.entries.size, refusedLines.size)
        }
    }

    @Test
    fun refusedAnchorsComeFirstAndEveryOneIsPresent() {
        val bindings = AnchorId.entries.associateWith { resolved(it) }
        val oneRefused = bindings + (AnchorId.OBSERVER_TITLE_SET to refused(AnchorId.OBSERVER_TITLE_SET))
        val lines = AnchorDiagnostics.bindings(set(oneRefused)).lineSequence().drop(1).toList()
        assertEquals(AnchorId.entries.size, lines.size)
        assertEquals(AnchorId.OBSERVER_TITLE_SET.wireName, lines.first().substringBefore('='))
        val ids = lines.map { it.substringBefore('=') }
        assertEquals(AnchorId.entries.map { it.wireName }.sorted(), ids.sorted())
    }

    @Test
    fun coverageReflectsWhichFeatureDomainsAreProven() {
        val bindings = AnchorId.entries.associateWith { resolved(it) }
        assertEquals("menu=READY;host=READY;execution=READY", AnchorDiagnostics.coverage(set(bindings)))

        val withoutMenu = bindings + (AnchorId.MENU_ITEM_FACTORY to refused(AnchorId.MENU_ITEM_FACTORY))
        assertEquals("menu=OFF;host=READY;execution=READY", AnchorDiagnostics.coverage(set(withoutMenu)))

        val withoutHost = bindings + (AnchorId.FRAME_HOST_ID to refused(AnchorId.FRAME_HOST_ID))
        assertEquals("menu=READY;host=OFF;execution=READY", AnchorDiagnostics.coverage(set(withoutHost)))
    }
}
