package dev.cem.host.discovery

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChromeDexFingerprinterTest {
    @Test
    fun sameDexContentHasSameFingerprintAcrossApkPaths() = withTempDirectory { directory ->
        val first = writeApk(directory, "first.apk", mapOf("classes.dex" to byteArrayOf(1, 2, 3, 4)))
        val second = writeApk(directory, "second.apk", mapOf("classes.dex" to byteArrayOf(1, 2, 3, 4)))
        val fingerprinter = ChromeDexFingerprinter()

        assertEquals(
            fingerprinter.fingerprint(first, emptyList()),
            fingerprinter.fingerprint(second, emptyList()),
        )
        assertNotNull(fingerprinter.fingerprint(first, emptyList()))
    }

    @Test
    fun changedBaseOrSplitDexChangesFingerprintAndSplitOrderDoesNot() = withTempDirectory { directory ->
        val base = writeApk(directory, "base.apk", mapOf("classes.dex" to byteArrayOf(1, 2, 3)))
        val splitA = writeApk(directory, "split-a.apk", mapOf("classes.dex" to byteArrayOf(4, 5)))
        val splitB = writeApk(directory, "split-b.apk", mapOf("classes.dex" to byteArrayOf(6, 7)))
        val changedSplit = writeApk(directory, "split-changed.apk", mapOf("classes.dex" to byteArrayOf(7, 6)))
        val changedBase = writeApk(directory, "base-changed.apk", mapOf("classes.dex" to byteArrayOf(3, 2, 1)))
        val fingerprinter = ChromeDexFingerprinter()
        val splitSet = listOf("config.en" to splitA, "chrome" to splitB)
        val fingerprint = fingerprinter.fingerprint(base, splitSet)

        assertNotNull(fingerprint)
        assertEquals(fingerprint, fingerprinter.fingerprint(base, splitSet.reversed()))
        assertTrue(fingerprint != fingerprinter.fingerprint(base, listOf("config.en" to changedSplit, "chrome" to splitB)))
        assertTrue(fingerprint != fingerprinter.fingerprint(changedBase, splitSet))
    }

    @Test
    fun multidexDoubleDigitChangesFingerprint() = withTempDirectory { directory ->
        val common = mapOf("classes.dex" to byteArrayOf(1), "classes2.dex" to byteArrayOf(2))
        val base = writeApk(directory, "base.apk", common + ("classes10.dex" to byteArrayOf(3)))
        val changed = writeApk(directory, "changed.apk", common + ("classes10.dex" to byteArrayOf(4)))
        val fingerprinter = ChromeDexFingerprinter()
        val original = fingerprinter.fingerprint(base, emptyList())

        assertNotNull(original)
        assertTrue(original != fingerprinter.fingerprint(changed, emptyList()))
    }

    @Test
    fun missingDexOrAnyBoundFailureReturnsNoFingerprint() = withTempDirectory { directory ->
        val noDex = writeApk(directory, "no-dex.apk", mapOf("resources.arsc" to byteArrayOf(1, 2, 3)))
        val largeDex = writeApk(directory, "large-dex.apk", mapOf("classes.dex" to byteArrayOf(1, 2, 3, 4)))

        assertNull(ChromeDexFingerprinter().fingerprint(noDex, emptyList()))
        assertNull(
            ChromeDexFingerprinter(maxDexEntryBytes = 3L)
                .fingerprint(largeDex, emptyList()),
        )
        assertNull(ChromeDexFingerprinter().fingerprint(File(directory, "missing.apk"), emptyList()))
    }

    private fun writeApk(directory: File, name: String, entries: Map<String, ByteArray>): File {
        val apk = File(directory, name)
        ZipOutputStream(apk.outputStream()).use { zip ->
            entries.toSortedMap().forEach { (entryName, bytes) ->
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return apk
    }

    private fun withTempDirectory(block: (File) -> Unit) {
        val directory = kotlin.io.path.createTempDirectory("chrome-dex-fingerprint-").toFile()
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }
}
