package dev.cem.runtime.install.nativebridge

import dev.cem.runtime.install.InstallPaths
import dev.cem.runtime.install.InstallSupport
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionIdNativeTest {
    private data class Vector(val name: String, val input: ByteArray, val expected: String)

    @Test
    fun javaVerifierMatchesOfficialChromiumVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.isNotEmpty())
        for (vector in vectors) {
            assertEquals(vector.name, vector.expected, InstallSupport.deriveExtensionId(vector.input))
            assertTrue(vector.name, InstallPaths.isExtensionId(vector.expected))
        }
    }

    @Test
    fun nativeBridgeIsOptionalAndMatchesWhenLoaded() {
        val vectors = loadVectors()
        if (ExtensionIdNative.isAvailable) {
            for (vector in vectors) {
                assertEquals(vector.name, vector.expected, ExtensionIdNative.deriveExtensionId(vector.input))
                assertEquals(vector.name, true, ExtensionIdNative.isValidExtensionId(vector.expected))
            }
            assertEquals(false, ExtensionIdNative.isValidExtensionId("q".repeat(32)))
            assertEquals(false, ExtensionIdNative.isValidExtensionId(""))
        } else {
            // The JVM unit test intentionally does not load an Android .so.
            assertNull(ExtensionIdNative.deriveExtensionId(byteArrayOf(1, 2, 3)))
            assertNull(ExtensionIdNative.isValidExtensionId("abcdefghijklmnopabcdefghijklmnop"))
        }
    }

    @Test
    fun nativeRejectsOversizedInputsWhenLoaded() {
        if (!ExtensionIdNative.isAvailable) return
        assertNull(ExtensionIdNative.deriveExtensionId(ByteArray(1024 * 1024 + 1)))
        assertEquals(false, ExtensionIdNative.isValidExtensionId("a".repeat(129)))
        assertEquals(false, ExtensionIdNative.isValidExtensionId("a".repeat(31)))
    }

    @Test
    fun internalDiagnosticDoesNotDependOnNativeAvailability() {
        val diagnostic = NativeExtensionIdDiagnostic.run()
        assertEquals(4, diagnostic.vectorCount)
        assertEquals(4, diagnostic.javaMatches)
        if (diagnostic.available) {
            assertEquals(4, diagnostic.nativeMatches)
            assertEquals(4, diagnostic.validChecks)
            assertEquals(1, diagnostic.invalidChecks)
        }
        assertTrue(diagnostic.summary(), diagnostic.passed)
    }

    private fun loadVectors(): List<Vector> {
        val root = System.getProperty("cem.repoRoot") ?: error("cem.repoRoot is not set")
        val file = File(root, "tests/fixtures/extension-id-vectors.tsv")
        check(file.isFile) { "missing ${file.absolutePath}" }
        return file.readLines(Charsets.UTF_8)
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val fields = line.split('\t')
                check(fields.size == 3) { "malformed vector: $line" }
                Vector(fields[0], hexToBytes(fields[1]), fields[2])
            }
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "odd hex length" }
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}
