package dev.cem.runtime.install

import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * Streams a ZIP payload from an untrusted stream into a disk-backed snapshot.
 *
 * Everything is validated before any installation state is touched:
 * - the compressed input itself is byte-bounded;
 * - each entry is byte-bounded, CRC checked and its expansion ratio bounded;
 * - paths are relative, separator-normalised and duplicate/conflict free;
 * - the total uncompressed size, disk budget and entry count are bounded;
 * - archive bytes are copied straight to the snapshot, never collected in a
 *   package-sized in-memory map.
 *
 * Nothing from the archive is ever used as a filesystem path. The caller's
 * stream is never closed.
 */
internal object ZipArchiveReader {
    private const val RATIO_CHECK_MIN_BYTES = 64L * 1024L

    fun read(input: InputStream, limits: InstallLimits, writer: SnapshotWriter) {
        val bounded = BoundedCountingInputStream(
            NonClosingInputStream(input),
            limits.maxArchiveBytes,
            "ZIP archive",
        )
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
                        drainDirectory(zip, entry.crc, path, limits)
                        writer.addDirectory(path)
                        zip.closeEntry()
                        continue
                    }

                    val compressedBefore = bounded.bytesRead
                    // ZipInputStream reports sizes inconsistently for entries
                    // written with a data descriptor, so the streaming bounds in
                    // SnapshotWriter are authoritative.
                    val written = writer.addFile(path, null, zip)
                    val compressed = bounded.bytesRead - compressedBefore
                    checkExpansion(path, written.length.toLong(), compressed, limits)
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

        if (!writer.contains("manifest.json")) {
            throw InstallException(
                InstallFailure.MISSING_MANIFEST,
                "ZIP archive does not contain manifest.json at its root",
            )
        }
    }

    /**
     * Reads a directory entry through the same bounded path so that
     * `closeEntry()` cannot inflate an unbounded payload behind our back.
     * Directory entries must be empty.
     */
    private fun drainDirectory(
        zip: ZipInputStream,
        declaredCrc: Long,
        path: String,
        limits: InstallLimits,
    ) {
        val crc = CRC32()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > limits.maxEntryBytes) {
                throw InstallException(
                    InstallFailure.LIMIT_EXCEEDED,
                    "directory entry '$path' exceeds the ${limits.maxEntryBytes} byte limit",
                )
            }
            crc.update(buffer, 0, read)
        }
        if (total != 0L) {
            throw InstallException(
                InstallFailure.INVALID_ARCHIVE,
                "directory entry '$path' contains data",
            )
        }
        if (declaredCrc >= 0L && declaredCrc != crc.value) {
            throw InstallException(
                InstallFailure.INVALID_ARCHIVE,
                "ZIP entry '$path' failed its CRC check",
            )
        }
    }

    /**
     * Rejects a single entry that expands beyond [InstallLimits.maxCompressionRatio].
     * The check is skipped for small entries and when the underlying stream had
     * already buffered bytes, which only makes the estimate more conservative.
     */
    private fun checkExpansion(
        path: String,
        expanded: Long,
        compressed: Long,
        limits: InstallLimits,
    ) {
        if (expanded < RATIO_CHECK_MIN_BYTES) return
        if (compressed <= 0L) return
        if (expanded / compressed > limits.maxCompressionRatio.toLong()) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "ZIP entry '$path' exceeds the ${limits.maxCompressionRatio}:1 expansion limit",
            )
        }
    }
}
