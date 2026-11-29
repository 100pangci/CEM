package dev.cem.runtime.install

import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SealedSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun streamingReadChecksEntriesTrailerAndEndOfFile() {
        val file = temporary.newFile().toPath()
        val limits = InstallLimits()
        val manifest = testManifest().toByteArray()
        val data = ByteArray(100_000) { it.toByte() }
        SealedSnapshot.write(file, mapOf("manifest.json" to manifest, "data.bin" to data), limits)
        val files = SealedSnapshot.read(file, limits)
        assertArrayEquals(manifest, files.getValue("manifest.json"))
        assertArrayEquals(data, files.getValue("data.bin"))

        val original = Files.readAllBytes(file)
        val entryTampered = original.copyOf().apply { this[60] = (this[60].toInt() xor 1).toByte() }
        val trailerTampered = original.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        for (malformed in listOf(entryTampered, trailerTampered, original.dropLast(1).toByteArray(), original + 0.toByte())) {
            Files.write(file, malformed)
            assertInstallFailure(InstallFailure.CORRUPT_STATE) { SealedSnapshot.read(file, limits) }
        }
    }
}
