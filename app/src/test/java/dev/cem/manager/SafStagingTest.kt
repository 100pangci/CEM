package dev.cem.manager

import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallationStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class SafStagingTest {
    @get:Rule val tmp = TemporaryFolder()
    private val manifest = """{"manifest_version":3,"version":"1","name":"SAF","permissions":["storage"],"content_scripts":[{"matches":["https://example.test/*"],"js":["src/content.js"]}]}"""

    @Test fun safeLogicalTreeUsesSamePreviewAndInstallBytes() {
        val files = mutableMapOf("opaque id for manifest" to manifest, "42" to "// original source")
        val tree = tree(mapOf(
            "root" to listOf(DocumentEntry("opaque id for manifest", "manifest.json", false), DocumentEntry("child", "src", true)),
            "child" to listOf(DocumentEntry("42", "content.js", false)),
        ), files)
        val root = tmp.newFolder().toPath()
        val install = InstallationStore(root)
        val preview = install.prepareZip(stage(tree).inputStream())
        assertTrue(install.list().isEmpty())
        assertEquals(setOf("storage"), preview.manifest.permissions)
        files["42"] = "// replaced by provider after preview"
        val committed = install.installPrepared(preview, setOf("storage"), null)
        assertFalse(committed.enabled)
        assertEquals("// original source", committed.readText("src/content.js"))
        val enabled = install.setEnabled(committed.id, true)
        val revoked = install.setGrantedPermissions(committed.id, emptySet())
        assertEquals(enabled.generation + 1, revoked.generation)
        assertTrue(revoked.enabled)
        assertEquals(emptySet<String>(), InstallationStore(root).get(committed.id).grantedPermissions)
    }

    @Test fun rejectedPreviewDoesNotCreateAnInstallation() {
        val store = InstallationStore(tmp.newFolder().toPath())
        val source = tree(mapOf("root" to listOf(DocumentEntry("m", "manifest.json", false))), mapOf("m" to manifest))
        val error = assertThrows(InstallException::class.java) { store.prepareZip(stage(source).inputStream()) }
        assertEquals(InstallFailure.NOT_FOUND, error.failure)
        assertTrue(store.list().isEmpty())
    }

    @Test fun rejectsTraversalAmbiguityAndProviderCycles() {
        assertFailure(InstallFailure.INVALID_PATH, listOf(DocumentEntry("file", "../evil.js", false)))
        assertFailure(InstallFailure.DUPLICATE_PATH, listOf(DocumentEntry("a", "same", false), DocumentEntry("b", "same", false)))
        assertFailure(InstallFailure.PATH_CONFLICT, listOf(DocumentEntry("root", "again", true)))
    }

    @Test fun rejectsSizeAndEntryOverflowBeforeSendingToInstaller() {
        val limits = InstallLimits(maxEntryBytes = 100, maxTotalBytes = 100, maxManifestBytes = 100, maxEntries = 1)
        val many = listOf(DocumentEntry("1", "one", false), DocumentEntry("2", "two", false))
        assertFailure(InstallFailure.LIMIT_EXCEEDED, many, limits)
        val file = DocumentEntry("file", "tooLarge", false)
        val oversize = tree(mapOf("root" to listOf(file)), mapOf("file" to "x".repeat(101)))
        assertEquals(InstallFailure.LIMIT_EXCEEDED, assertThrows(InstallException::class.java) { stage(oversize, limits) }.failure)
    }

    private fun assertFailure(expected: InstallFailure, children: List<DocumentEntry>, limits: InstallLimits = InstallLimits()) {
        val tree = tree(mapOf("root" to children), emptyMap())
        assertEquals(expected, assertThrows(InstallException::class.java) { stage(tree, limits) }.failure)
    }

    private fun stage(tree: DocumentTree, limits: InstallLimits = InstallLimits()): ByteArray =
        ByteArrayOutputStream().also { stageDocumentTree(tree, "root", it, limits) }.toByteArray()

    private fun tree(nodes: Map<String, List<DocumentEntry>>, files: Map<String, String>) = object : DocumentTree {
        override fun children(parent: String, visit: (DocumentEntry) -> Unit) = nodes[parent].orEmpty().forEach(visit)
        override fun open(id: String) = files.getValue(id).byteInputStream()
    }
}
