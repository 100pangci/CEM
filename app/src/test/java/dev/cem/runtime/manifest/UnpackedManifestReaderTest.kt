package dev.cem.runtime.manifest

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UnpackedManifestReaderTest {
    @Rule
    @JvmField
    val temporary = TemporaryFolder()

    private val validManifest = """
        {
          "manifest_version": 3,
          "name": "CEM Reader Fixture",
          "version": "1.0",
          "content_scripts": [{
            "matches": ["http://localhost/*"],
            "js": ["content.js"],
            "run_at": "document_start",
            "world": "ISOLATED",
            "all_frames": true
          }]
        }
    """.trimIndent()

    @Test
    fun readsManifestInsideAuthorizedRoot() {
        val root = temporary.newFolder("root").toPath()
        val extension = Files.createDirectory(root.resolve("extension"))
        writeManifest(extension.resolve("manifest.json"), validManifest)

        val result = UnpackedManifestReader(root).read(extension)

        assertTrue(result is ManifestParseResult.Accepted)
        val manifest = (result as ManifestParseResult.Accepted).manifest
        assertEquals("CEM Reader Fixture", manifest.name)
        assertEquals(listOf("content.js"), manifest.contentScripts.single().js)
    }

    @Test
    fun acceptsTheAuthorizedRootItselfAsExtensionDirectory() {
        val root = temporary.newFolder("root").toPath()
        writeManifest(root.resolve("manifest.json"), validManifest)

        val result = UnpackedManifestReader(root).read(root)

        assertTrue(result is ManifestParseResult.Accepted)
    }

    @Test
    fun rejectsRelativeAndOutsideDirectories() {
        val root = temporary.newFolder("root").toPath()
        val outside = temporary.newFolder("outside").toPath()
        writeManifest(outside.resolve("manifest.json"), validManifest)
        val reader = UnpackedManifestReader(root)

        assertThrows(UnpackedExtensionException::class.java) {
            reader.read(outside)
        }
        assertThrows(UnpackedExtensionException::class.java) {
            reader.read(Paths.get("relative"))
        }
    }

    @Test
    fun rejectsManifestAboveByteLimit() {
        val root = temporary.newFolder("root").toPath()
        val extension = Files.createDirectory(root.resolve("extension"))
        writeManifest(extension.resolve("manifest.json"), validManifest)

        val reader = UnpackedManifestReader(root, maxManifestBytes = 8)

        assertThrows(UnpackedExtensionException::class.java) {
            reader.read(extension)
        }
    }

    @Test
    fun rejectsMissingAndNonRegularManifestFiles() {
        val root = temporary.newFolder("root").toPath()
        val missing = Files.createDirectory(root.resolve("missing"))
        val directory = Files.createDirectory(root.resolve("directory"))
        Files.createDirectory(directory.resolve("manifest.json"))
        val reader = UnpackedManifestReader(root)

        assertThrows(UnpackedExtensionException::class.java) {
            reader.read(missing)
        }
        assertThrows(UnpackedExtensionException::class.java) {
            reader.read(directory)
        }
    }

    @Test
    fun rejectsInvalidUtf8() {
        val root = temporary.newFolder("root").toPath()
        val extension = Files.createDirectory(root.resolve("extension"))
        Files.write(extension.resolve("manifest.json"), byteArrayOf(0xC3.toByte(), 0x28))

        assertThrows(UnpackedExtensionException::class.java) {
            UnpackedManifestReader(root).read(extension)
        }
    }

    @Test
    fun rejectsSymlinkedManifestFile() {
        val root = temporary.newFolder("root").toPath()
        val extension = Files.createDirectory(root.resolve("extension"))
        val target = root.resolve("outside.json")
        writeManifest(target, validManifest)
        try {
            Files.createSymbolicLink(extension.resolve("manifest.json"), target)
        } catch (exception: Exception) {
            Assume.assumeNoException(exception)
            return
        }

        assertThrows(UnpackedExtensionException::class.java) {
            UnpackedManifestReader(root).read(extension)
        }
    }

    @Test
    fun rejectsSymlinkedDirectoryBelowAuthorizedRoot() {
        val root = temporary.newFolder("root").toPath()
        val real = Files.createDirectory(root.resolve("real"))
        writeManifest(real.resolve("manifest.json"), validManifest)
        val link = root.resolve("linked")
        try {
            Files.createSymbolicLink(link, real)
        } catch (exception: Exception) {
            Assume.assumeNoException(exception)
            return
        }

        assertThrows(UnpackedExtensionException::class.java) {
            UnpackedManifestReader(root).read(link)
        }
    }

    @Test
    fun enforcesPathComponentLimit() {
        val root = temporary.newFolder("root").toPath()
        val nested = Files.createDirectories(root.resolve("a/b"))
        writeManifest(nested.resolve("manifest.json"), validManifest)

        assertThrows(UnpackedExtensionException::class.java) {
            UnpackedManifestReader(root, maxPathComponents = 1).read(nested)
        }
    }

    @Test
    fun returnsStructuredParserRejectionInsteadOfThrowing() {
        val root = temporary.newFolder("root").toPath()
        val extension = Files.createDirectory(root.resolve("extension"))
        writeManifest(
            extension.resolve("manifest.json"),
            """{"manifest_version":2,"name":"X","version":"1"}""",
        )

        val result = UnpackedManifestReader(root).read(extension)

        assertTrue(result is ManifestParseResult.Rejected)
        val issues = (result as ManifestParseResult.Rejected).issues
        assertEquals("$.manifest_version", issues.single().path)
        assertEquals(ManifestIssueCode.UNSUPPORTED_VALUE, issues.single().code)
    }

    private fun writeManifest(path: Path, text: String) {
        Files.write(path, text.toByteArray(Charsets.UTF_8))
    }
}
