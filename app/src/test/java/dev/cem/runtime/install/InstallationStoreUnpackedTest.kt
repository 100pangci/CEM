package dev.cem.runtime.install

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstallationStoreUnpackedTest {
    @Rule
    @JvmField
    val temporary = TemporaryFolder()

    @Test
    fun failsClosedWhenSecureDirectoryStreamIsUnavailable() {
        val source = temporary.newFolder("source").toPath()
        Files.write(source.resolve("manifest.json"), testManifest().toByteArray())
        val store = InstallationStore(temporary.newFolder("root").toPath())

        Assume.assumeFalse(
            "filesystem provides SecureDirectoryStream",
            supportsSecureDirectoryStream(source),
        )

        assertInstallFailure(InstallFailure.UNSUPPORTED_SOURCE) {
            store.installUnpacked(source)
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun installsPrivateUnpackedDirectoryWhenSupported() {
        val source = temporary.newFolder("source").toPath()
        val manifest = testManifest(scripts = listOf("nested/content.js"))
        Files.write(source.resolve("manifest.json"), manifest.toByteArray())
        Files.createDirectory(source.resolve("nested"))
        Files.write(source.resolve("nested/content.js"), TEST_SCRIPT.toByteArray())
        val store = InstallationStore(temporary.newFolder("root").toPath())
        Assume.assumeTrue(
            "filesystem does not provide SecureDirectoryStream",
            supportsSecureDirectoryStream(source),
        )

        val installed = store.installUnpacked(source)

        assertFalse(installed.enabled)
        assertEquals(TEST_SCRIPT, installed.readText("nested/content.js"))
        assertEquals(manifest, installed.readText("manifest.json"))
        assertEquals(1, store.list().size)
    }

    @Test
    fun rejectsSymlinksInTheStagingDirectory() {
        val source = temporary.newFolder("source").toPath()
        val outside = temporary.newFile("outside.js").toPath()
        Files.write(outside, "outside".toByteArray())
        Files.write(source.resolve("manifest.json"), testManifest().toByteArray())
        try {
            Files.createSymbolicLink(source.resolve("link.js"), outside)
        } catch (exception: Exception) {
            Assume.assumeNoException(exception)
            return
        }
        val store = InstallationStore(temporary.newFolder("root").toPath())
        Assume.assumeTrue(
            "filesystem does not provide SecureDirectoryStream",
            supportsSecureDirectoryStream(source),
        )

        assertInstallFailure(InstallFailure.INVALID_PATH) {
            store.installUnpacked(source)
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun rejectsMissingManifest() {
        val source = temporary.newFolder("source").toPath()
        Files.write(source.resolve("content.js"), TEST_SCRIPT.toByteArray())
        val store = InstallationStore(temporary.newFolder("root").toPath())
        Assume.assumeTrue(
            "filesystem does not provide SecureDirectoryStream",
            supportsSecureDirectoryStream(source),
        )

        assertInstallFailure(InstallFailure.MISSING_MANIFEST) {
            store.installUnpacked(source)
        }
    }

    @Test
    fun rejectsGroupWritableStagingDirectoryOnPosix() {
        val source = temporary.newFolder("source").toPath()
        Files.write(source.resolve("manifest.json"), testManifest().toByteArray())
        val view = Files.getFileAttributeView(source, PosixFileAttributeView::class.java)
        Assume.assumeTrue("POSIX permissions are not available", view != null)
        Assume.assumeTrue(
            "filesystem does not provide SecureDirectoryStream",
            supportsSecureDirectoryStream(source),
        )
        Files.setPosixFilePermissions(
            source,
            PosixFilePermissions.fromString("rwxrwxrwx"),
        )
        val store = InstallationStore(temporary.newFolder("root").toPath())

        assertInstallFailure(InstallFailure.UNSUPPORTED_SOURCE) {
            store.installUnpacked(source)
        }
    }

    @Test
    fun rejectsAFileAsTheSource() {
        val file = temporary.newFile("source-file").toPath()
        val store = InstallationStore(temporary.newFolder("root").toPath())

        assertInstallFailure(InstallFailure.NOT_FOUND) {
            store.installUnpacked(file)
        }
    }

    private fun supportsSecureDirectoryStream(directory: Path): Boolean {
        val stream = Files.newDirectoryStream(directory)
        return try {
            stream is SecureDirectoryStream<*>
        } finally {
            stream.close()
        }
    }
}
