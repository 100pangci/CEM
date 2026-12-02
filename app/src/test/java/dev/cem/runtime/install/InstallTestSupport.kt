package dev.cem.runtime.install

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.function.ThrowingRunnable

internal const val TEST_SCRIPT = "console.log('cem');"

internal fun testManifest(
    name: String = "CEM Store Fixture",
    version: String = "1.0",
    permissions: List<String> = emptyList(),
    key: String? = null,
    scripts: List<String> = listOf("content.js"),
    matches: List<String> = listOf("http://localhost/*"),
): String {
    val builder = StringBuilder(256)
    builder.append("""{"manifest_version":3,"name":""")
    builder.append(jsonString(name))
    builder.append(""","version":""")
    builder.append(jsonString(version))
    if (permissions.isNotEmpty()) {
        builder.append(""","permissions":[""")
        builder.append(permissions.joinToString(",") { jsonString(it) })
        builder.append(']')
    }
    if (key != null) {
        builder.append(""","key":""")
        builder.append(jsonString(key))
    }
    if (scripts.isNotEmpty()) {
        builder.append(""","content_scripts":[{"matches":[""")
        builder.append(matches.joinToString(",") { jsonString(it) })
        builder.append("""],"js":[""")
        builder.append(scripts.joinToString(",") { jsonString(it) })
        builder.append("""],"run_at":"document_start","world":"ISOLATED","all_frames":true}]""")
    }
    builder.append('}')
    return builder.toString()
}

internal fun zipOf(entries: List<Pair<String, ByteArray>>): ByteArray {
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
        for ((name, data) in entries) {
            val entry = ZipEntry(name)
            zip.putNextEntry(entry)
            if (data.isNotEmpty()) zip.write(data)
            zip.closeEntry()
        }
    }
    return output.toByteArray()
}

internal fun zipOf(entries: Map<String, ByteArray>): ByteArray =
    zipOf(entries.entries.map { it.key to it.value })

internal fun storedZipOf(entries: List<Pair<String, ByteArray>>): ByteArray {
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
        for ((name, data) in entries) {
            val entry = ZipEntry(name)
            entry.method = ZipEntry.STORED
            entry.size = data.size.toLong()
            entry.compressedSize = data.size.toLong()
            entry.crc = CRC32().apply { update(data) }.value
            zip.putNextEntry(entry)
            zip.write(data)
            zip.closeEntry()
        }
    }
    return output.toByteArray()
}

/**
 * Builds a stored ZIP by hand so tests can express archives that
 * `ZipOutputStream` refuses to create, such as duplicate entry names.
 */
internal fun rawStoredZipOf(entries: List<Pair<String, ByteArray>>): ByteArray {
    val output = ByteArrayOutputStream()
    val offsets = IntArray(entries.size)
    val names = entries.map { it.first.toByteArray(Charsets.UTF_8) }
    val crcs = entries.map { (_, data) -> CRC32().apply { update(data) }.value.toInt() }
    val flags = 0x0800 // UTF-8 names.

    for (index in entries.indices) {
        offsets[index] = output.size()
        val name = names[index]
        val data = entries[index].second
        writeIntLe(output, 0x04034B50)
        writeShortLe(output, 20) // version needed
        writeShortLe(output, flags)
        writeShortLe(output, 0) // stored
        writeShortLe(output, 0) // time
        writeShortLe(output, 0) // date
        writeIntLe(output, crcs[index])
        writeIntLe(output, data.size)
        writeIntLe(output, data.size)
        writeShortLe(output, name.size)
        writeShortLe(output, 0) // extra
        output.write(name)
        output.write(data)
    }

    val centralStart = output.size()
    for (index in entries.indices) {
        val name = names[index]
        val data = entries[index].second
        writeIntLe(output, 0x02014B50)
        writeShortLe(output, 20) // version made by
        writeShortLe(output, 20) // version needed
        writeShortLe(output, flags)
        writeShortLe(output, 0) // stored
        writeShortLe(output, 0) // time
        writeShortLe(output, 0) // date
        writeIntLe(output, crcs[index])
        writeIntLe(output, data.size)
        writeIntLe(output, data.size)
        writeShortLe(output, name.size)
        writeShortLe(output, 0) // extra
        writeShortLe(output, 0) // comment
        writeShortLe(output, 0) // disk
        writeShortLe(output, 0) // internal attributes
        writeIntLe(output, 0) // external attributes
        writeIntLe(output, offsets[index])
        output.write(name)
    }
    val centralSize = output.size() - centralStart

    writeIntLe(output, 0x06054B50)
    writeShortLe(output, 0) // disk
    writeShortLe(output, 0) // central directory disk
    writeShortLe(output, entries.size)
    writeShortLe(output, entries.size)
    writeIntLe(output, centralSize)
    writeIntLe(output, centralStart)
    writeShortLe(output, 0) // comment
    return output.toByteArray()
}

private fun writeShortLe(output: ByteArrayOutputStream, value: Int) {
    output.write(value and 0xFF)
    output.write((value ushr 8) and 0xFF)
}

private fun writeIntLe(output: ByteArrayOutputStream, value: Int) {
    output.write(value and 0xFF)
    output.write((value ushr 8) and 0xFF)
    output.write((value ushr 16) and 0xFF)
    output.write((value ushr 24) and 0xFF)
}

internal fun installZip(
    store: InstallationStore,
    manifest: String = testManifest(),
    files: Map<String, ByteArray> = mapOf("content.js" to TEST_SCRIPT.toByteArray()),
    granted: Set<String> = emptySet(),
    updateId: String? = null,
): InstalledExtension {
    val entries = LinkedHashMap<String, ByteArray>()
    entries["manifest.json"] = manifest.toByteArray(Charsets.UTF_8)
    entries.putAll(files)
    return store.installZip(ByteArrayInputStream(zipOf(entries)), granted, updateId)
}

internal fun installBytes(
    store: InstallationStore,
    bytes: ByteArray,
    granted: Set<String> = emptySet(),
    updateId: String? = null,
): InstalledExtension = store.installZip(ByteArrayInputStream(bytes), granted, updateId)

/**
 * Writes the Phase 1/2 in-memory `CEMSNAP1` format so tests can prove that a
 * Phase 3 store still loads existing installations.
 */
internal fun writeLegacySnapshot(target: Path, files: Map<String, ByteArray>) {
    val body = ByteArrayOutputStream()
    DataOutputStream(body).use { data ->
        data.write("CEMSNAP1".toByteArray(Charsets.US_ASCII))
        data.writeInt(1)
        data.writeInt(files.size)
        for ((path, bytes) in files) {
            val pathBytes = path.toByteArray(Charsets.UTF_8)
            data.writeInt(pathBytes.size)
            data.write(pathBytes)
            data.writeInt(bytes.size)
            data.writeInt(CRC32().apply { update(bytes) }.value.toInt())
            data.write(bytes)
        }
    }
    val bodyBytes = body.toByteArray()
    val trailer = CRC32().apply { update(bodyBytes) }.value.toInt()
    val output = ByteArrayOutputStream(bodyBytes.size + 4)
    output.write(bodyBytes)
    DataOutputStream(output).use { it.writeInt(trailer) }
    Files.write(target, output.toByteArray())
}

internal fun assertInstallFailure(
    vararg expected: InstallFailure,
    block: () -> Unit,
): InstallException {
    val exception = assertThrows(InstallException::class.java, ThrowingRunnable { block() })
    assertTrue(
        "expected one of ${expected.toList()} but was ${exception.failure}: ${exception.message}",
        exception.failure in expected,
    )
    return exception
}

internal object TestKeys {
    val first: KeyPair by lazy { generate() }
    val second: KeyPair by lazy { generate() }

    val firstBase64: String
        get() = Base64.getEncoder().encodeToString(first.public.encoded)

    val secondBase64: String
        get() = Base64.getEncoder().encodeToString(second.public.encoded)

    private fun generate(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
}

private fun jsonString(value: String): String = buildString(value.length + 2) {
    append('"')
    for (character in value) {
        when (character) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(character)
        }
    }
    append('"')
}
