package dev.cem.runtime.install

import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SealedSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun stage(
        files: Map<String, ByteArray>,
        limits: InstallLimits = InstallLimits(),
    ): StagedSnapshot {
        val directory = temporary.newFolder().toPath()
        return SealedSnapshot.stage(directory, limits) { writer ->
            for ((path, bytes) in files) {
                writer.addFile(path, bytes.size.toLong(), bytes.inputStream())
            }
        }
    }

    @Test
    fun diskBackedSnapshotReadsEntriesAndDetectsEntryTampering() {
        val limits = InstallLimits()
        val manifest = testManifest().toByteArray()
        val data = ByteArray(100_000) { it.toByte() }
        val staged = stage(linkedMapOf("manifest.json" to manifest, "data.bin" to data), limits)
        val snapshot = SealedSnapshot.open(staged.path, limits)

        assertEquals(2, snapshot.entryCount)
        assertEquals((manifest.size + data.size).toLong(), snapshot.totalBytes)
        assertEquals(manifest.size.toLong(), snapshot.sizeOf("manifest.json"))
        assertArrayEquals(manifest, snapshot.read("manifest.json"))
        assertArrayEquals(data, snapshot.read("data.bin"))
        assertEquals(2, staged.index.entries.size)
        assertTrue(staged.index.entries.values.all { it.sha256.size == 32 })

        val original = Files.readAllBytes(staged.path)
        // The first payload byte follows the 16-byte header. Flipping it must be
        // caught by the per-entry SHA-256 when that entry is read.
        val entryTampered = original.copyOf().apply { this[16] = (this[16].toInt() xor 1).toByte() }
        Files.write(staged.path, entryTampered)
        assertInstallFailure(InstallFailure.CORRUPT_STATE) {
            SealedSnapshot.open(staged.path, limits).read("manifest.json")
        }

        Files.write(staged.path, original)
        val footerTampered = original.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        val truncated = original.dropLast(1).toByteArray()
        val appended = original + 0.toByte()
        for (malformed in listOf(footerTampered, truncated, appended)) {
            Files.write(staged.path, malformed)
            assertInstallFailure(InstallFailure.CORRUPT_STATE) {
                SealedSnapshot.open(staged.path, limits)
            }
        }
    }

    @Test
    fun legacyV1SnapshotRemainsReadable() {
        val limits = InstallLimits()
        val manifest = testManifest().toByteArray()
        val data = "legacy payload".toByteArray()
        val file = temporary.newFile().toPath()
        writeLegacySnapshot(file, linkedMapOf("manifest.json" to manifest, "data.bin" to data))

        val snapshot = SealedSnapshot.open(file, limits)

        assertEquals(2, snapshot.entryCount)
        assertArrayEquals(manifest, snapshot.read("manifest.json"))
        assertArrayEquals(data, snapshot.read("data.bin"))
        assertEquals("legacy payload", snapshot.readText("data.bin"))
    }

    @Test
    fun writerRejectsDuplicateAndConflictingPaths() {
        val directory = temporary.newFolder().toPath()
        val limits = InstallLimits()
        assertInstallFailure(InstallFailure.DUPLICATE_PATH) {
            SealedSnapshot.stage(directory, limits) { writer ->
                writer.addFile("a.js", 1, byteArrayOf(1).inputStream())
                writer.addFile("a.js", 1, byteArrayOf(1).inputStream())
            }
        }
        assertInstallFailure(InstallFailure.PATH_CONFLICT) {
            SealedSnapshot.stage(directory, limits) { writer ->
                writer.addFile("a", 1, byteArrayOf(1).inputStream())
                writer.addFile("a/b.js", 1, byteArrayOf(1).inputStream())
            }
        }
        assertTrueEmpty(directory)
    }

    private fun assertTrueEmpty(directory: java.nio.file.Path) {
        Files.newDirectoryStream(directory).use { stream ->
            assertEquals(0, stream.count())
        }
    }
}
