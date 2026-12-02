package dev.cem.runtime.install

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstallationStoreSecurityTest {
    @Rule
    @JvmField
    val temporary = TemporaryFolder()

    private fun newRoot(name: String = "root"): Path = temporary.newFolder(name).toPath()

    @Test
    fun zipRejectsUnsafePaths() {
        val store = InstallationStore(newRoot())
        val unsafeNames = listOf(
            "../evil.js",
            "/abs.js",
            "a/../../evil.js",
            "a\\evil.js",
            "a//b.js",
            "./a.js",
            "a.js?x",
            "a.js#x",
            "dir/./a.js",
            " ",
            "a/..",
            "C:\\evil.js",
            "a:b.js",
        )

        for (name in unsafeNames) {
            val zip = zipOf(
                listOf(
                    "manifest.json" to testManifest().toByteArray(),
                    name to "x".toByteArray(),
                ),
            )
            assertInstallFailure(InstallFailure.INVALID_PATH) {
                installBytes(store, zip)
            }
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun zipRejectsOversizedPathsAndComponentCounts() {
        val store = InstallationStore(newRoot())
        val longName = "a".repeat(2_000) + ".js"
        assertInstallFailure(InstallFailure.LIMIT_EXCEEDED) {
            installBytes(
                store,
                zipOf(
                    listOf(
                        "manifest.json" to testManifest().toByteArray(),
                        longName to "x".toByteArray(),
                    ),
                ),
            )
        }

        val manyComponents = (1..100).joinToString("/") { "d$it" } + "/file.js"
        assertInstallFailure(InstallFailure.LIMIT_EXCEEDED) {
            installBytes(
                store,
                zipOf(
                    listOf(
                        "manifest.json" to testManifest().toByteArray(),
                        manyComponents to "x".toByteArray(),
                    ),
                ),
            )
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun zipRejectsDuplicatePaths() {
        val store = InstallationStore(newRoot())
        val duplicate = rawStoredZipOf(
            listOf(
                "manifest.json" to testManifest().toByteArray(),
                "a.js" to "1".toByteArray(),
                "a.js" to "2".toByteArray(),
            ),
        )

        assertInstallFailure(InstallFailure.DUPLICATE_PATH) {
            installBytes(store, duplicate)
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun zipRejectsFileDirectoryConflicts() {
        val store = InstallationStore(newRoot())

        val fileUsedAsDirectory = zipOf(
            listOf(
                "manifest.json" to testManifest().toByteArray(),
                "a" to "1".toByteArray(),
                "a/b.js" to "2".toByteArray(),
            ),
        )
        assertInstallFailure(InstallFailure.PATH_CONFLICT) {
            installBytes(store, fileUsedAsDirectory)
        }

        val directoryUsedAsFile = zipOf(
            listOf(
                "manifest.json" to testManifest().toByteArray(),
                "a/" to ByteArray(0),
                "a" to "x".toByteArray(),
            ),
        )
        assertInstallFailure(InstallFailure.PATH_CONFLICT) {
            installBytes(store, directoryUsedAsFile)
        }

        val nestedDirectoryUsedAsFile = zipOf(
            listOf(
                "manifest.json" to testManifest().toByteArray(),
                "x/y/" to ByteArray(0),
                "x" to "x".toByteArray(),
            ),
        )
        assertInstallFailure(InstallFailure.PATH_CONFLICT) {
            installBytes(store, nestedDirectoryUsedAsFile)
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun zipRejectsDirectoryEntriesWithData() {
        val store = InstallationStore(newRoot())
        val zip = zipOf(
            listOf(
                "manifest.json" to testManifest().toByteArray(),
                "dir/" to ByteArray(2_048) { 'x'.code.toByte() },
            ),
        )

        assertInstallFailure(InstallFailure.INVALID_ARCHIVE) {
            installBytes(store, zip)
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun zipRequiresRootManifest() {
        val store = InstallationStore(newRoot())

        assertInstallFailure(InstallFailure.MISSING_MANIFEST) {
            installBytes(store, zipOf(mapOf("content.js" to "x".toByteArray())))
        }
        assertInstallFailure(InstallFailure.MISSING_MANIFEST) {
            installBytes(
                store,
                zipOf(
                    listOf(
                        "manifest.json/" to ByteArray(0),
                        "content.js" to "x".toByteArray(),
                    ),
                ),
            )
        }
        assertInstallFailure(InstallFailure.MISSING_MANIFEST) {
            installBytes(
                store,
                zipOf(
                    mapOf(
                        "sub/manifest.json" to testManifest().toByteArray(),
                        "content.js" to "x".toByteArray(),
                    ),
                ),
            )
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun zipRejectsCrcMismatch() {
        val store = InstallationStore(newRoot())
        val payload = "CEM_CRC_TARGET_PAYLOAD".toByteArray()
        val zip = storedZipOf(
            listOf(
                "manifest.json" to testManifest().toByteArray(),
                "payload.js" to payload,
            ),
        )
        val index = indexOf(zip, payload)
        assertTrue("payload marker not found", index >= 0)
        zip[index + 4] = (zip[index + 4].toInt() xor 0x01).toByte()

        assertInstallFailure(InstallFailure.INVALID_ARCHIVE) {
            installBytes(store, zip)
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun zipEnforcesPerEntryLimit() {
        val root = newRoot()
        val store = InstallationStore(
            root,
            InstallLimits(
                maxEntryBytes = 256,
                maxTotalBytes = 1_024,
                maxManifestBytes = 256,
            ),
        )
        val zip = zipOf(
            mapOf(
                "manifest.json" to testManifest().toByteArray(),
                "payload.js" to ByteArray(300) { 'x'.code.toByte() },
            ),
        )

        assertInstallFailure(InstallFailure.LIMIT_EXCEEDED) {
            installBytes(store, zip)
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun zipEnforcesTotalLimitAndDecompressionBound() {
        val root = newRoot()
        val store = InstallationStore(
            root,
            InstallLimits(
                maxEntryBytes = 4_096,
                maxTotalBytes = 4_196,
                maxManifestBytes = 512,
            ),
        )
        val zip = zipOf(
            mapOf(
                "manifest.json" to testManifest().toByteArray(),
                "payload.js" to ByteArray(4_096) { 'x'.code.toByte() },
            ),
        )

        assertInstallFailure(InstallFailure.LIMIT_EXCEEDED) {
            installBytes(store, zip)
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun zipEnforcesEntryCountAndArchiveByteLimits() {
        val root = newRoot()
        val entryLimited = InstallationStore(root, InstallLimits(maxEntries = 1))
        assertInstallFailure(InstallFailure.LIMIT_EXCEEDED) {
            installZip(entryLimited)
        }

        val otherRoot = newRoot("archive-root")
        val archiveLimited = InstallationStore(
            otherRoot,
            InstallLimits(maxArchiveBytes = 16),
        )
        assertInstallFailure(InstallFailure.LIMIT_EXCEEDED) {
            installZip(archiveLimited)
        }
        assertTrue(archiveLimited.list().isEmpty())
    }

    @Test
    fun readTextRejectsTraversalAndInvalidEncoding() {
        val store = InstallationStore(newRoot())
        val manifest = testManifest(scripts = emptyList())
        val installed = installZip(
            store = store,
            manifest = manifest,
            files = mapOf(
                "bad.bin" to byteArrayOf(0xC3.toByte(), 0x28),
                "ok.txt" to "ok".toByteArray(),
            ),
        )

        assertInstallFailure(InstallFailure.INVALID_TEXT) {
            installed.readText("bad.bin")
        }
        for (path in listOf(
            "../manifest.json",
            "/manifest.json",
            "a\\b",
            "",
            "nested/../manifest.json",
            "a//b",
            "a?b",
            "a#b",
            " ",
        )) {
            assertInstallFailure(InstallFailure.INVALID_PATH) {
                installed.readText(path)
            }
        }
        assertInstallFailure(InstallFailure.NOT_FOUND) {
            installed.readText("missing.txt")
        }
        assertEquals("ok", installed.readText("ok.txt"))
        assertEquals(manifest, installed.readText("manifest.json"))
    }

    @Test
    fun rejectsInvalidManifestKeys() {
        val store = InstallationStore(newRoot())

        assertInstallFailure(
            InstallFailure.MANIFEST_REJECTED,
            InstallFailure.INVALID_KEY,
        ) {
            installZip(store, testManifest(key = "not-base64!"))
        }
        val randomDer = java.util.Base64.getEncoder().encodeToString(
            ByteArray(64) { it.toByte() },
        )
        assertInstallFailure(
            InstallFailure.MANIFEST_REJECTED,
            InstallFailure.INVALID_KEY,
        ) {
            installZip(store, testManifest(key = randomDer))
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun rootMustBeAnExistingPrivateDirectory() {
        assertInstallFailure(InstallFailure.INVALID_ROOT) {
            InstallationStore(temporary.newFolder().toPath().resolve("missing"))
        }

        val file = temporary.newFile("root-file").toPath()
        assertInstallFailure(InstallFailure.INVALID_ROOT) {
            InstallationStore(file)
        }
    }

    @Test
    fun rejectsSymlinkedOrForeignRoots() {
        val root = newRoot()
        val outside = newRoot("outside")
        val link = temporary.root.toPath().resolve("linked-root")
        try {
            Files.createSymbolicLink(link, root)
        } catch (exception: Exception) {
            Assume.assumeNoException(exception)
            return
        }
        assertInstallFailure(InstallFailure.INVALID_ROOT) {
            InstallationStore(link)
        }

        val markerRoot = newRoot("marker-root")
        Files.write(
            markerRoot.resolve(".cem-install-store"),
            "different-format".toByteArray(),
        )
        assertInstallFailure(InstallFailure.INVALID_ROOT) {
            InstallationStore(markerRoot)
        }

        val childRoot = newRoot("child-root")
        try {
            Files.createSymbolicLink(childRoot.resolve("extensions"), outside)
        } catch (exception: Exception) {
            Assume.assumeNoException(exception)
            return
        }
        assertInstallFailure(InstallFailure.INVALID_ROOT) {
            InstallationStore(childRoot)
        }
    }

    @Test
    fun rejectsGroupWritableRootOnPosixFilesystems() {
        val root = newRoot()
        val view = Files.getFileAttributeView(root, PosixFileAttributeView::class.java)
        Assume.assumeTrue("POSIX permissions are not available", view != null)
        Files.setPosixFilePermissions(
            root,
            PosixFilePermissions.fromString("rwxrwxrwx"),
        )

        assertInstallFailure(InstallFailure.INVALID_ROOT) {
            InstallationStore(root)
        }
    }

    @Test
    fun rejectsEntriesThatExpandBeyondTheCompressionRatio() {
        val store = InstallationStore(
            newRoot(),
            InstallLimits(
                maxEntryBytes = 2L * 1024 * 1024,
                maxTotalBytes = 2L * 1024 * 1024,
                maxManifestBytes = 512 * 1024,
                maxCompressionRatio = 10,
                minFreeDiskBytes = 0L,
            ),
        )

        assertInstallFailure(InstallFailure.LIMIT_EXCEEDED) {
            installZip(
                store = store,
                files = mapOf(
                    "content.js" to TEST_SCRIPT.toByteArray(),
                    "bomb.bin" to ByteArray(1_000_000),
                ),
            )
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun installFailsWhenTheFreeDiskReserveCannotBeMet() {
        val store = InstallationStore(
            newRoot(),
            InstallLimits(minFreeDiskBytes = Long.MAX_VALUE),
        )

        assertInstallFailure(InstallFailure.INSUFFICIENT_SPACE) {
            installZip(store)
        }
        assertTrue(store.list().isEmpty())
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty()) return 0
        outer@ for (index in 0..haystack.size - needle.size) {
            for (offset in needle.indices) {
                if (haystack[index + offset] != needle[offset]) continue@outer
            }
            return index
        }
        return -1
    }
}
