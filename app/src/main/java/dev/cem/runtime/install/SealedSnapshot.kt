package dev.cem.runtime.install

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.CRC32

/**
 * Facade over both snapshot formats.
 *
 * Current installs stream into the disk-backed `CEMSNAP2` format (see
 * [SnapshotWriter]). Phase 1 and Phase 2 stores wrote the single-file,
 * fully in-memory `CEMSNAP1` format; [open] still reads that format so existing
 * user installations and states remain valid after the upgrade.
 *
 * Untrusted payload paths are never used as filesystem paths. For `CEMSNAP2`,
 * only the trailing index is read eagerly; payload entries are read by offset on
 * demand and verified against their individual SHA-256.
 *
 * The per-entry SHA-256 values detect corrupted or partially written payload
 * bytes. They are **not** an authenticity proof and do not prove publisher
 * authorship. Package authenticity comes from CRX3 verification and the
 * recorded [VerifiedRelease]; an unsigned ZIP has no cryptographic release proof
 * at all. The snapshot file itself is protected by the private, single-owner
 * store root. The legacy `CEMSNAP1` format keeps its CRC32 checks because its
 * bytes were already written and must remain readable.
 */
internal object SealedSnapshot {
    private val MAGIC_V1 = "CEMSNAP1".toByteArray(Charsets.US_ASCII)
    private const val VERSION_V1 = 1
    private const val TRAILER_BYTES = 4
    private const val SHA256_BYTES = 32

    /**
     * Streams a new payload into [directory] and returns the staged immutable
     * snapshot. The temporary file is deleted if [populate] or [finish] fails.
     */
    fun stage(
        directory: Path,
        limits: InstallLimits,
        populate: (SnapshotWriter) -> Unit,
    ): StagedSnapshot {
        SnapshotWriter.create(directory, limits).use { writer ->
            populate(writer)
            return writer.finish()
        }
    }

    /**
     * Opens a snapshot for reading, accepting both the current disk-backed
     * format and the legacy in-memory format.
     */
    fun open(source: Path, limits: InstallLimits): ResourceSnapshot {
        val attributes = attributes(source)
        if (!attributes.isRegularFile) throw corrupt("snapshot must be a regular file")
        val header = ByteArray(SNAPSHOT_HEADER_BYTES)
        try {
            FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                if (attributes.size() < MAGIC_V1.size.toLong()) throw corrupt("snapshot is truncated")
                readFully(channel, header, minOf(header.size.toLong(), attributes.size()).toInt(), 0)
            }
        } catch (exception: InstallException) {
            throw exception
        } catch (exception: IOException) {
            throw corrupt("cannot read installation snapshot", exception)
        } catch (exception: UnsupportedOperationException) {
            throw corrupt("filesystem does not support safe snapshot reads", exception)
        }

        return when {
            header.copyOfRange(0, MAGIC_V1.size).contentEquals(MAGIC_V1) -> {
                if (attributes.size() > limits.maxLegacySnapshotBytes) {
                    throw corrupt(
                        "legacy snapshot exceeds the ${limits.maxLegacySnapshotBytes} byte limit",
                    )
                }
                MemoryResourceSnapshot(readLegacy(source, limits), limits)
            }
            header.copyOfRange(0, MAGIC_V1.size)
                .contentEquals(SNAPSHOT_MAGIC_V2.toByteArray(Charsets.US_ASCII)) -> {
                if (attributes.size() > limits.maxSnapshotBytes) {
                    throw corrupt("snapshot exceeds the ${limits.maxSnapshotBytes} byte limit")
                }
                readV2(source, attributes.size(), header, limits)
            }
            else -> throw corrupt("snapshot magic is invalid")
        }
    }

    private fun readV2(
        source: Path,
        size: Long,
        header: ByteArray,
        limits: InstallLimits,
    ): ResourceSnapshot {
        val version = ByteBuffer.wrap(header, 8, 4).int
        if (version != SNAPSHOT_VERSION_V2) throw corrupt("unsupported snapshot version $version")
        if (ByteBuffer.wrap(header, 12, 4).int != 0) throw corrupt("snapshot header is invalid")
        if (size < SNAPSHOT_HEADER_BYTES + SNAPSHOT_FOOTER_BYTES) {
            throw corrupt("snapshot is truncated")
        }

        return try {
            FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                if (channel.size() != size) throw corrupt("snapshot size changed while opening")
                val footer = ByteArray(SNAPSHOT_FOOTER_BYTES)
                readFully(channel, footer, SNAPSHOT_FOOTER_BYTES, size - SNAPSHOT_FOOTER_BYTES)
                val footerBuffer = ByteBuffer.wrap(footer)
                val indexOffset = footerBuffer.long
                val indexLength = footerBuffer.int
                val indexCrc = footerBuffer.int.toLong() and 0xFFFF_FFFFL
                if (indexOffset < SNAPSHOT_HEADER_BYTES ||
                    indexLength.toLong() !in 1L..limits.maxIndexBytes ||
                    indexOffset + indexLength.toLong() + SNAPSHOT_FOOTER_BYTES != size
                ) {
                    throw corrupt("snapshot index location is invalid")
                }
                val indexBytes = ByteArray(indexLength)
                readFully(channel, indexBytes, indexLength, indexOffset)
                if (InstallSupport.crc32(indexBytes) != indexCrc) {
                    throw corrupt("snapshot index checksum does not match")
                }
                val entries = parseIndex(indexBytes, indexOffset, limits)
                FileResourceSnapshot(source, SnapshotIndex(entries, size), limits)
            }
        } catch (exception: InstallException) {
            throw exception
        } catch (exception: IOException) {
            throw corrupt("cannot read installation snapshot", exception)
        } catch (exception: UnsupportedOperationException) {
            throw corrupt("filesystem does not support safe snapshot reads", exception)
        }
    }

    private fun parseIndex(
        indexBytes: ByteArray,
        indexOffset: Long,
        limits: InstallLimits,
    ): Map<String, SnapshotEntry> = try {
        DataInputStream(indexBytes.inputStream()).use { input ->
            val count = input.readInt()
            if (count !in 0..limits.maxEntries) throw corrupt("snapshot entry count is invalid")
            val entries = LinkedHashMap<String, SnapshotEntry>(count)
            val directories = HashSet<String>()
            var totalBytes = 0L
            repeat(count) {
                val pathLength = input.readInt()
                if (pathLength !in 1..limits.maxPathChars * 4) {
                    throw corrupt("snapshot path length is invalid")
                }
                val pathBytes = ByteArray(pathLength)
                input.readFully(pathBytes)
                val path = InstallSupport.decodeUtf8(
                    pathBytes,
                    InstallFailure.CORRUPT_STATE,
                    "snapshot path",
                )
                if (InstallPaths.normalizeFilePath(path, limits) != path) {
                    throw corrupt("snapshot path is ambiguous")
                }
                val offset = input.readLong()
                val length = input.readInt()
                val sha256 = ByteArray(SHA256_BYTES)
                input.readFully(sha256)
                if (offset < SNAPSHOT_HEADER_BYTES || length < 0 ||
                    length.toLong() > limits.maxEntryBytes ||
                    offset > indexOffset - length.toLong()
                ) {
                    throw corrupt("snapshot entry range is invalid")
                }
                totalBytes += length
                if (totalBytes > limits.maxTotalBytes) {
                    throw corrupt("snapshot payload exceeds the total limit")
                }
                if (entries.containsKey(path) || directories.contains(path)) {
                    throw corrupt("snapshot contains a duplicate or conflicting path")
                }
                var ancestorEnd = path.indexOf('/')
                while (ancestorEnd >= 0) {
                    val ancestor = path.substring(0, ancestorEnd)
                    if (entries.containsKey(ancestor)) {
                        throw corrupt("snapshot path is both a file and a directory")
                    }
                    directories.add(ancestor)
                    ancestorEnd = path.indexOf('/', ancestorEnd + 1)
                }
                entries[path] = SnapshotEntry(path, offset, length, sha256)
            }
            if (input.read() != -1) throw corrupt("snapshot index has trailing data")
            if (entries.size != count) throw corrupt("snapshot entry count does not match")
            var end = SNAPSHOT_HEADER_BYTES.toLong()
            for (entry in entries.values.sortedBy { it.offset }) {
                if (entry.offset < end) throw corrupt("snapshot entry ranges overlap")
                end = entry.offset + entry.length.toLong()
            }
            entries
        }
    } catch (exception: InstallException) {
        throw exception
    } catch (exception: EOFException) {
        throw corrupt("snapshot index is truncated", exception)
    } catch (exception: IOException) {
        throw corrupt("cannot decode snapshot index", exception)
    }

    /**
     * Legacy `CEMSNAP1` decoder. The entire legacy file is bounded by
     * [InstallLimits.maxLegacySnapshotBytes] and is materialised in memory; it is
     * only used to keep pre-Phase-3 installations readable.
     */
    private fun readLegacy(source: Path, limits: InstallLimits): Map<String, ByteArray> {
        try {
            if (Files.isSymbolicLink(source)) {
                throw corrupt("snapshot must not be a symbolic link")
            }
            val attributes = attributes(source)
            if (!attributes.isRegularFile) throw corrupt("snapshot must be a regular file")
            if (attributes.size() > limits.maxLegacySnapshotBytes) {
                throw corrupt(
                    "legacy snapshot exceeds the ${limits.maxLegacySnapshotBytes} byte limit",
                )
            }
            if (attributes.size() < MAGIC_V1.size.toLong() + TRAILER_BYTES) {
                throw corrupt("snapshot is truncated")
            }
            return FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val size = channel.size()
                if (size !in (MAGIC_V1.size + 8L + TRAILER_BYTES)..limits.maxLegacySnapshotBytes) {
                    throw corrupt("snapshot size is invalid")
                }
                val raw = DataInputStream(
                    BufferedInputStream(Channels.newInputStream(channel), 64 * 1024),
                )
                val body = SnapshotBody(raw, size - TRAILER_BYTES)
                val files = decodeLegacy(DataInputStream(body), body, limits)
                val expectedTrailer = raw.readInt().toLong() and 0xFFFF_FFFFL
                if (expectedTrailer != body.crc.value) {
                    throw corrupt("snapshot checksum does not match")
                }
                if (raw.read() != -1) throw corrupt("snapshot has trailing data")
                files
            }
        } catch (exception: InstallException) {
            throw exception
        } catch (exception: IOException) {
            throw corrupt("cannot read installation snapshot", exception)
        } catch (exception: UnsupportedOperationException) {
            throw corrupt("filesystem does not support safe snapshot reads", exception)
        }
    }

    private fun decodeLegacy(
        input: DataInputStream,
        body: SnapshotBody,
        limits: InstallLimits,
    ): Map<String, ByteArray> {
        val builder = FileSetBuilder(limits)
        var payloadRemaining = limits.maxTotalBytes
        try {
            val magic = ByteArray(MAGIC_V1.size)
            input.readFully(magic)
            if (!magic.contentEquals(MAGIC_V1)) throw corrupt("snapshot magic is invalid")
            val version = input.readInt()
            if (version != VERSION_V1) throw corrupt("unsupported snapshot version $version")
            val count = input.readInt()
            if (count !in 0..limits.maxEntries) throw corrupt("snapshot entry count is invalid")
            repeat(count) {
                val pathLength = input.readInt()
                if (pathLength !in 1..limits.maxPathChars * 4 || pathLength > body.remaining) {
                    throw corrupt("snapshot path length is invalid")
                }
                val pathBytes = ByteArray(pathLength)
                input.readFully(pathBytes)
                val path = InstallSupport.decodeUtf8(
                    pathBytes,
                    InstallFailure.CORRUPT_STATE,
                    "snapshot path",
                )
                if (InstallPaths.normalizeFilePath(path, limits) != path) {
                    throw corrupt("snapshot path is ambiguous")
                }

                val dataLength = input.readInt()
                val expectedCrc = input.readInt().toLong() and 0xFFFF_FFFFL
                if (dataLength < 0 || dataLength.toLong() > limits.maxEntryBytes ||
                    dataLength > payloadRemaining || dataLength > body.remaining
                ) {
                    throw corrupt("snapshot entry length is invalid")
                }
                payloadRemaining -= dataLength
                val data = ByteArray(dataLength)
                input.readFully(data)
                if (InstallSupport.crc32(data) != expectedCrc) {
                    throw corrupt("snapshot entry checksum does not match")
                }
                builder.addFile(path, data)
            }
            if (body.remaining != 0L) throw corrupt("snapshot has trailing data")
        } catch (exception: InstallException) {
            if (exception.failure == InstallFailure.CORRUPT_STATE) throw exception
            throw corrupt("snapshot is malformed", exception)
        } catch (exception: EOFException) {
            throw corrupt("snapshot is truncated", exception)
        }

        if (!builder.contains("manifest.json")) {
            throw corrupt("snapshot does not contain manifest.json")
        }
        return builder.build()
    }

    /** Length-bounded stream that checksums only the body, excluding the trailer. */
    private class SnapshotBody(private val source: InputStream, size: Long) : InputStream() {
        val crc = CRC32()
        var remaining = size
            private set

        override fun read(): Int {
            if (remaining == 0L) return -1
            val value = source.read()
            if (value >= 0) {
                crc.update(value)
                remaining--
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return -1
            val received = source.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (received > 0) {
                crc.update(buffer, offset, received)
                remaining -= received
            }
            return received
        }
    }

    private fun attributes(path: Path): BasicFileAttributes {
        if (Files.isSymbolicLink(path)) {
            throw corrupt("snapshot must not be a symbolic link")
        }
        return try {
            Files.readAttributes(
                path,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (exception: IOException) {
            throw corrupt("cannot read snapshot attributes", exception)
        }
    }

    private fun readFully(channel: FileChannel, target: ByteArray, length: Int, offset: Long) {
        channel.position(offset)
        val buffer = ByteBuffer.wrap(target, 0, length)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) throw corrupt("snapshot is truncated")
        }
    }

    private fun corrupt(message: String, cause: Throwable? = null): InstallException =
        InstallException(InstallFailure.CORRUPT_STATE, message, cause)
}
