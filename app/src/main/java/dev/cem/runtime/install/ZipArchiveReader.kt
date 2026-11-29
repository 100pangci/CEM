package dev.cem.runtime.install

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * Reads a ZIP payload from an untrusted stream into a bounded, flat file set.
 *
 * Everything is validated before any installation state is touched:
 * - the compressed input itself is byte-bounded;
 * - each entry is byte-bounded and its CRC is checked;
 * - paths are relative, separator-normalised and duplicate/conflict free;
 * - the total uncompressed size and entry count are bounded.
 *
 * Nothing is extracted to disk. The caller's stream is never closed.
 */
internal object ZipArchiveReader {
    fun read(input: InputStream, limits: InstallLimits): Map<String, ByteArray> {
        val bounded = BoundedCountingInputStream(
            NonClosingInputStream(input),
            limits.maxArchiveBytes,
            "ZIP archive",
        )
        val builder = FileSetBuilder(limits)
        var rawEntries = 0

        try {
            ZipInputStream(bounded, Charsets.UTF_8).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    rawEntries += 1
                    if (rawEntries > limits.maxEntries) {
                        throw InstallException(
                            InstallFailure.LIMIT_EXCEEDED,
                            "ZIP archive exceeds the ${limits.maxEntries} entry limit",
                        )
                    }
                    val rawName = entry.name
                        ?: throw InstallException(
                            InstallFailure.INVALID_ARCHIVE,
                            "ZIP entry has no name",
                        )
                    val isDirectory = entry.isDirectory || rawName.endsWith('/')
                    val path = InstallPaths.normalizeArchivePath(rawName, isDirectory, limits)
                    if (isDirectory) {
                        // Do not let closeEntry() decompress an unbounded directory
                        // entry behind our back. Read it through the same bounded
                        // path and require it to be empty.
                        val bytes = readEntry(zip, entry.crc, path, limits)
                        if (bytes.isNotEmpty()) {
                            throw InstallException(
                                InstallFailure.INVALID_ARCHIVE,
                                "directory entry '$path' contains data",
                            )
                        }
                        builder.addDirectory(path)
                        zip.closeEntry()
                        continue
                    }

                    val bytes = readEntry(zip, entry.crc, path, limits)
                    builder.addFile(path, bytes)
                    zip.closeEntry()
                }
            }
        } catch (exception: InstallException) {
            throw exception
        } catch (exception: ZipException) {
            throw InstallException(
                InstallFailure.INVALID_ARCHIVE,
                "ZIP archive is malformed",
                exception,
            )
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.INVALID_ARCHIVE,
                "ZIP archive cannot be read",
                exception,
            )
        } catch (exception: IllegalArgumentException) {
            throw InstallException(
                InstallFailure.INVALID_ARCHIVE,
                "ZIP archive contains an invalid entry",
                exception,
            )
        }

        if (!builder.contains("manifest.json")) {
            throw InstallException(
                InstallFailure.MISSING_MANIFEST,
                "ZIP archive does not contain manifest.json at its root",
            )
        }
        return builder.build()
    }

    private fun readEntry(
        zip: ZipInputStream,
        declaredCrc: Long,
        path: String,
        limits: InstallLimits,
    ): ByteArray {
        val output = ByteArrayOutputStream(minOf(limits.maxEntryBytes, 8_192L).toInt())
        val crc = CRC32()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            total += read
            if (total > limits.maxEntryBytes) {
                throw InstallException(
                    InstallFailure.LIMIT_EXCEEDED,
                    "ZIP entry '$path' exceeds the ${limits.maxEntryBytes} byte limit",
                )
            }
            crc.update(buffer, 0, read)
            output.write(buffer, 0, read)
        }
        if (declaredCrc >= 0 && declaredCrc != crc.value) {
            throw InstallException(
                InstallFailure.INVALID_ARCHIVE,
                "ZIP entry '$path' failed its CRC check",
            )
        }
        return output.toByteArray()
    }
}
