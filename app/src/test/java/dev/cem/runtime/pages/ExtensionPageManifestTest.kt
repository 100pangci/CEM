package dev.cem.runtime.pages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionPageManifestTest {
    private fun declared(result: ExtensionPageDeclarationResult): ExtensionPageDeclaration {
        assertTrue("expected a declaration but was $result", result is ExtensionPageDeclarationResult.Declared)
        return (result as ExtensionPageDeclarationResult.Declared).declaration
    }

    @Test
    fun popupIsDeclaredFromActionDefaultPopup() {
        val declaration = declared(
            ExtensionPageManifest.declaration(
                pageJson("""{"manifest_version":3,"name":"x","version":"1","action":{"default_popup":"pages/popup.html"}}"""),
                ExtensionPageKind.POPUP,
            ),
        )
        assertEquals(ExtensionPageKind.POPUP, declaration.kind)
        assertEquals("pages/popup.html", declaration.path)
        assertEquals("$.action.default_popup", declaration.sourceField)
        assertEquals(ExtensionPagePresentation.DIALOG, declaration.presentation)
    }

    @Test
    fun emptyDefaultPopupMeansNoPopup() {
        assertEquals(
            ExtensionPageDeclarationResult.NotDeclared,
            ExtensionPageManifest.declaration(
                pageJson("""{"manifest_version":3,"name":"x","version":"1","action":{"default_popup":""}}"""),
                ExtensionPageKind.POPUP,
            ),
        )
    }

    @Test
    fun missingDeclarationsAreNotDeclared() {
        val manifest = pageJson("""{"manifest_version":3,"name":"x","version":"1"}""")
        assertEquals(
            ExtensionPageDeclarationResult.NotDeclared,
            ExtensionPageManifest.declaration(manifest, ExtensionPageKind.POPUP),
        )
        assertEquals(
            ExtensionPageDeclarationResult.NotDeclared,
            ExtensionPageManifest.declaration(manifest, ExtensionPageKind.OPTIONS),
        )
    }

    @Test
    fun popupRejectsUnsafeOrNonHtmlPaths() {
        val invalid = listOf(
            "/popup.html",
            "../popup.html",
            "pages/../popup.html",
            "pages//popup.html",
            "pages\\popup.html",
            "popup.html?x=1",
            "popup.html#fragment",
            "%2e%2e/popup.html",
            "popup.txt",
            "popup.html ",
            "popup.html%00",
            "a/" + "b/".repeat(65) + "popup.html",
        )
        for (path in invalid) {
            val result = ExtensionPageManifest.declaration(
                pageJson("""{"action":{"default_popup":${kotlinx.serialization.json.JsonPrimitive(path)}}}"""),
                ExtensionPageKind.POPUP,
            )
            assertTrue("expected rejection for '$path', got $result", result is ExtensionPageDeclarationResult.Rejected)
        }
    }

    @Test
    fun popupRejectsWrongType() {
        val result = ExtensionPageManifest.declaration(
            pageJson("""{"action":{"default_popup":42}}"""),
            ExtensionPageKind.POPUP,
        )
        assertTrue(result is ExtensionPageDeclarationResult.Rejected)
    }

    @Test
    fun optionsUiIsDeclaredAndRespectsOpenInTab() {
        val manifest = pageJson(
            """{"options_ui":{"page":"options.html","open_in_tab":true}}""",
        )
        val declaration = declared(ExtensionPageManifest.declaration(manifest, ExtensionPageKind.OPTIONS))
        assertEquals(ExtensionPageKind.OPTIONS, declaration.kind)
        assertEquals("options.html", declaration.path)
        assertEquals(true, declaration.openInTab)
        assertEquals(ExtensionPagePresentation.TAB, declaration.presentation)
        assertEquals("$.options_ui.page", declaration.sourceField)
    }

    @Test
    fun optionsUiDefaultsToEmbeddedDialogMetadata() {
        val declaration = declared(
            ExtensionPageManifest.declaration(
                pageJson("""{"options_ui":{"page":"options.html"}}"""),
                ExtensionPageKind.OPTIONS,
            ),
        )
        assertEquals(false, declaration.openInTab)
        assertEquals(ExtensionPagePresentation.DIALOG, declaration.presentation)
    }

    @Test
    fun optionsUiRejectsNonBooleanOpenInTab() {
        val result = ExtensionPageManifest.declaration(
            pageJson("""{"options_ui":{"page":"options.html","open_in_tab":"yes"}}"""),
            ExtensionPageKind.OPTIONS,
        )
        assertTrue(result is ExtensionPageDeclarationResult.Rejected)
    }

    @Test
    fun legacyOptionsPageIsDeclaredAsTab() {
        val declaration = declared(
            ExtensionPageManifest.declaration(
                pageJson("""{"options_page":"options.html"}"""),
                ExtensionPageKind.OPTIONS,
            ),
        )
        assertEquals("options.html", declaration.path)
        assertEquals(true, declaration.openInTab)
        assertEquals("$.options_page", declaration.sourceField)
    }

    @Test
    fun optionsUiTakesPrecedenceOverLegacyOptionsPage() {
        val declaration = declared(
            ExtensionPageManifest.declaration(
                pageJson("""{"options_ui":{"page":"new.html"},"options_page":"old.html"}"""),
                ExtensionPageKind.OPTIONS,
            ),
        )
        assertEquals("new.html", declaration.path)
        assertEquals("$.options_ui.page", declaration.sourceField)
    }

    @Test
    fun optionsUiWithoutPageFallsBackToLegacyOptionsPage() {
        val declaration = declared(
            ExtensionPageManifest.declaration(
                pageJson("""{"options_ui":{"open_in_tab":true},"options_page":"options.html"}"""),
                ExtensionPageKind.OPTIONS,
            ),
        )
        assertEquals("options.html", declaration.path)
        assertEquals("$.options_page", declaration.sourceField)
    }
}
