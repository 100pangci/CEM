package dev.cem.runtime.install

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

internal const val SNAPSHOT_MAGIC_V2 = "CEMSNAP2"
internal const val SNAPSHOT_VERSION_V2 = 2
internal const val SNAPSHOT_HEADER_BYTES = 16
internal const val SNAPSHOT_FOOTER_BYTES = 16

/**
 * A completed, immutable snapshot that has not yet been committed into an
 * extension directory. [index] is the validated in-memory directory of entries;
 * the payload bytes stay on disk.
 */
internal class StagedSnapshot internal constructor(
    internal val path: Path,
    internal val index: SnapshotIndex,
    internal val limits: InstallLimits,
) {
    fun resources(): ResourceSnapshot = FileResourceSnapshot(path, index, limits)

    fun resourcesAt(target: Path): ResourceSnapshot = FileResourceSnapshot(target, index, limits)

    fun discard() {
        runCatching { Files.deleteIfExists(path) }
    }
}

/**
 * Streaming writer for the disk-backed snapshot format.
 *
 * Layout (big endian):
 * ```
 * "CEMSNAP2"                8 bytes
 * version                    int32 (2)
 * reserved                   int32 (0)
 * data region                concatenated entry bytes
 * index:
 *   entry count              int32
 *   repeated entries:
 *     path length            int32
 *     path bytes
 *     data offset            int64 (absolute)
 *     data length            int32
 *     data SHA-256           32 bytes
 * footer:
 *   index offset             int64
 *   index length             int32
 *   index CRC32              int32
 * ```
 *
 * Data is copied from the source stream directly to disk while a per-entry
 * SHA-256 is updated incrementally. Only the entry table (paths, offsets,
 * lengths and hashes) is retained in memory, so a 154 MB package never needs a
 * 154 MB heap allocation. The caller is expected to write into a private
 * temporary directory and atomically move [StagedSnapshot.path] into an
 * extension directory.
 *
 * The per-entry SHA-256 detects corrupted or partially written payload bytes.
 * It is not an authenticity proof; CRX3 signatures and [VerifiedRelease] are
 * the authenticity boundary for signed packages. The footer still uses CRC32
 * because it protects only the small, eagerly validated index.
 */
internal class SnapshotWriter private constructor(
    private val path: Path,
    private val channel: FileChannel,
    private val limits: InstallLimits,
) : AutoCloseable {
    private val entries = LinkedHashMap<String, SnapshotEntry>()
    private val directories = HashSet<String>()
    private var totalBytes: Long = 0L
    private var bytesSinceDiskCheck: Long = 0L
    private var finished = false

    val entryCount: Int
        get() = entries.size + directories.size

    val bytesWritten: Long
        get() = totalBytes

    fun contains(path: String): Boolean = entries.containsKey(path)

    fun addDirectory(path: String) {
        requireOpen()
        val normalized = InstallPaths.normalizeFilePath(path, limits)
        if (normalized != path) {
            throw InstallException(InstallFailure.INVALID_PATH, "snapshot path is ambiguous")
        }
        val segments = path.split('/')
        val current = StringBuilder(path.length)
        for (segment in segments) {
            if (current.isNotEmpty()) current.append('/')
            current.append(segment)
            val candidate = current.toString()
            if (entries.containsKey(candidate)) {
                throw InstallException(
                    InstallFailure.PATH_CONFLICT,
                    "path '$candidate' is used as both a file and a directory",
                )
            }
            directories.add(candidate)
        }
        checkEntryCount()
    }

    /**
     * Copies [input] until EOF into the snapshot and returns its logical entry.
     * [expectedBytes] is the size reported by the source metadata, when known;
     * a mismatch while copying means the staging source changed underneath us.
     */
    fun addFile(path: String, expectedBytes: Long?, input: InputStream): SnapshotEntry {
        requireOpen()
        val normalized = InstallPaths.normalizeFilePath(path, limits)
        if (normalized != path) {
            throw InstallException(InstallFailure.INVALID_PATH, "snapshot path is ambiguous")
        }
        if (expectedBytes != null && expectedBytes > limits.maxEntryBytes) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "file '$path' exceeds the ${limits.maxEntryBytes} byte limit",
            )
        }
        prepareFile(path)

        val offset = channel.position()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var length = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            length += read
            if (length > limits.maxEntryBytes) {
                throw InstallException(
                    InstallFailure.LIMIT_EXCEEDED,
                    "file '$path' exceeds the ${limits.maxEntryBytes} byte limit",
                )
            }
            if (totalBytes + length > limits.maxTotalBytes) {
                throw InstallException(
                    InstallFailure.LIMIT_EXCEEDED,
                    "payload exceeds the ${limits.maxTotalBytes} byte limit",
                )
            }
            writeFully(buffer, read)
            digest.update(buffer, 0, read)
            checkDiskPeriodically(read.toLong())
        }
        if (expectedBytes != null && expectedBytes >= 0L && expectedBytes != length) {
            throw InstallException(
                InstallFailure.INVALID_ARCHIVE,
                "entry '$path' changed while it was being read",
            )
        }

        val entry = SnapshotEntry(path, offset, length.toInt(), digest.digest())
        entries[path] = entry
        totalBytes += length
        checkEntryCount()
        return entry
    }

    fun finish(): StagedSnapshot {
        requireOpen()
        val sorted = entries.values.sortedBy { it.path }
        val indexBytes = encodeIndex(sorted)
        if (indexBytes.size.toLong() > limits.maxIndexBytes) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "snapshot index exceeds the ${limits.maxIndexBytes} byte limit",
            )
        }
        val indexOffset = channel.position()
        writeFully(indexBytes, indexBytes.size)
        val indexCrc = InstallSupport.crc32(indexBytes)
        val footer = ByteBuffer.allocate(SNAPSHOT_FOOTER_BYTES)
            .putLong(indexOffset)
            .putInt(indexBytes.size)
            .putInt(indexCrc.toInt())
            .array()
        writeFully(footer, footer.size)
        channel.force(true)
        channel.close()
        finished = true
        val fileSize = indexOffset + indexBytes.size + SNAPSHOT_FOOTER_BYTES
        return StagedSnapshot(
            path,
            SnapshotIndex(sorted.associateByTo(LinkedHashMap()) { it.path }, fileSize),
            limits,
        )
    }

    override fun close() {
        if (finished) return
        runCatching { channel.close() }
        runCatching { Files.deleteIfExists(path) }
    }

    private fun prepareFile(path: String) {
        if (entries.containsKey(path)) {
            throw InstallException(InstallFailure.DUPLICATE_PATH, "duplicate file path '$path'")
        }
        if (directories.contains(path)) {
            throw InstallException(
                InstallFailure.PATH_CONFLICT,
                "path '$path' is used as both a file and a directory",
            )
        }
        var ancestorEnd = path.indexOf('/')
        while (ancestorEnd >= 0) {
            val ancestor = path.substring(0, ancestorEnd)
            if (entries.containsKey(ancestor)) {
                throw InstallException(
                    InstallFailure.PATH_CONFLICT,
                    "file '$ancestor' is also used as a directory",
                )
            }
            directories.add(ancestor)
            ancestorEnd = path.indexOf('/', ancestorEnd + 1)
        }
        checkEntryCount(extraFiles = 1)
    }

    private fun checkEntryCount(extraFiles: Int = 0) {
        if (entries.size + extraFiles + directories.size > limits.maxEntries) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "payload exceeds the ${limits.maxEntries} entry limit",
            )
        }
    }

    private fun encodeIndex(sorted: List<SnapshotEntry>): ByteArray {
        val output = ByteArrayOutputStream(minOf(limits.maxIndexBytes, 64L * 1024L).toInt())
        DataOutputStream(output).use { data ->
            data.writeInt(sorted.size)
            for (entry in sorted) {
                val pathBytes = entry.path.toByteArray(Charsets.UTF_8)
                data.writeInt(pathBytes.size)
                data.write(pathBytes)
                data.writeLong(entry.offset)
                data.writeInt(entry.length)
                if (entry.sha256.size != 32) {
                    throw InstallException(
                        InstallFailure.IO,
                        "snapshot entry hash has an invalid length",
                    )
                }
                data.write(entry.sha256)
            }
        }
        return output.toByteArray()
    }

    private fun writeFully(bytes: ByteArray, length: Int) {
        val buffer = ByteBuffer.wrap(bytes, 0, length)
        while (buffer.hasRemaining()) {
            channel.write(buffer)
        }
    }

    private fun checkDiskPeriodically(bytes: Long) {
        bytesSinceDiskCheck += bytes
        if (bytesSinceDiskCheck < DISK_CHECK_INTERVAL_BYTES) return
        bytesSinceDiskCheck = 0L
        checkDisk(path.parent, limits.minFreeDiskBytes)
    }

    private fun requireOpen() {
        if (finished) throw IllegalStateException("snapshot writer is already finished")
    }

    companion object {
        private const val COPY_BUFFER_BYTES = 64 * 1024
        private const val DISK_CHECK_INTERVAL_BYTES = 8L * 1024 * 1024

        fun create(directory: Path, limits: InstallLimits): SnapshotWriter {
            checkDisk(directory, limits.minFreeDiskBytes)
            val path = try {
                Files.createTempFile(directory, "payload-", ".tmp")
            } catch (exception: IOException) {
                throw InstallException(
                    InstallFailure.IO,
                    "cannot allocate a snapshot temporary file",
                    exception,
                )
            }
            var channel: FileChannel? = null
            try {
                channel = FileChannel.open(
                    path,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS,
                )
                val header = ByteBuffer.allocate(SNAPSHOT_HEADER_BYTES)
                    .put(SNAPSHOT_MAGIC_V2.toByteArray(Charsets.US_ASCII))
                    .putInt(SNAPSHOT_VERSION_V2)
                    .putInt(0)
                    .array()
                val buffer = ByteBuffer.wrap(header)
                while (buffer.hasRemaining()) channel.write(buffer)
                return SnapshotWriter(path, channel, limits)
            } catch (exception: IOException) {
                runCatching { channel?.close() }
                runCatching { Files.deleteIfExists(path) }
                throw InstallException(
                    InstallFailure.IO,
                    "cannot create a disk-backed snapshot",
                    exception,
                )
            }
        }

        fun checkDisk(directory: Path, minimumFreeBytes: Long) {
            val usable = usableSpace(directory) ?: return
            if (usable in 1 until minimumFreeBytes) {
                throw InstallException(
                    InstallFailure.INSUFFICIENT_SPACE,
                    "installation requires at least $minimumFreeBytes free bytes",
                )
            }
        }

        /**
         * Android's `UnixFileSystemProvider.getFileStore` can throw [SecurityException] for an
         * app-private directory, so fall back to [File.getUsableSpace], which uses a different
         * permitted filesystem query. A zero result means the query is unsupported; the bounded
         * write still fails with [InstallFailure.IO] if the disk is actually full.
         */
        private fun usableSpace(directory: Path): Long? {
            try {
                return Files.getFileStore(directory).usableSpace
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            } catch (_: UnsupportedOperationException) {
            }
            return try {
                directory.toFile().usableSpace.takeIf { it > 0L }
            } catch (_: SecurityException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            }
        }
    }
}
