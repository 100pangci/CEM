package dev.cem.runtime.install

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.CRC32

/**
 * Length-bounded sealed snapshot format.
 *
 * Layout (big endian):
 * ```
 * "CEMSNAP1"                 8 bytes
 * version                    int32 (1)
 * entry count                int32
 * repeated entries:
 *   path length              int32 (UTF-8 byte count)
 *   path bytes
 *   data length              int32
 *   data CRC32               int32
 *   data bytes
 * trailer CRC32              int32  (all preceding bytes)
 * ```
 *
 * The format stores every payload file inside one flat container. Untrusted
 * paths are never used as filesystem paths, for either writing or reading. A
 * snapshot is written to a temporary file, fsynced and atomically renamed by
 * [InstallationStore]; this class itself is only a codec.
 */
internal object SealedSnapshot {
    private val MAGIC = "CEMSNAP1".toByteArray(Charsets.US_ASCII)
    private const val VERSION = 1
    private const val TRAILER_BYTES = 4

    fun write(target: Path, files: Map<String, ByteArray>, limits: InstallLimits) {
        val entries = files.entries.sortedBy { it.key }
        var total = 0L
        for ((path, data) in entries) {
            val normalized = InstallPaths.normalizeFilePath(path, limits)
            if (normalized != path) {
                throw InstallException(InstallFailure.INVALID_PATH, "snapshot path is ambiguous")
            }
            if (data.size.toLong() > limits.maxEntryBytes) {
                throw InstallException(
                    InstallFailure.LIMIT_EXCEEDED,
                    "snapshot entry '$path' exceeds the entry limit",
                )
            }
            total += data.size.toLong()
            if (total > limits.maxTotalBytes) {
                throw InstallException(
                    InstallFailure.LIMIT_EXCEEDED,
                    "snapshot payload exceeds the total limit",
                )
            }
        }
        if (entries.size > limits.maxEntries) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "snapshot exceeds the entry count limit",
            )
        }

        try {
            FileChannel.open(
                target,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
                LinkOption.NOFOLLOW_LINKS,
            ).use { channel ->
                val buffered = BufferedOutputStream(Channels.newOutputStream(channel), 64 * 1024)
                val crcStream = Crc32CountingOutputStream(buffered, limits.maxSnapshotBytes)
                val data = DataOutputStream(crcStream)
                data.write(MAGIC)
                data.writeInt(VERSION)
                data.writeInt(entries.size)
                for ((path, bytes) in entries) {
                    val pathBytes = path.toByteArray(Charsets.UTF_8)
                    if (pathBytes.size > limits.maxPathChars * 4) {
                        throw InstallException(
                            InstallFailure.LIMIT_EXCEEDED,
                            "snapshot path is too long",
                        )
                    }
                    data.writeInt(pathBytes.size)
                    data.write(pathBytes)
                    data.writeInt(bytes.size)
                    data.writeInt(InstallSupport.crc32(bytes).toInt())
                    data.write(bytes)
                }
                data.flush()
                val trailer = DataOutputStream(buffered)
                trailer.writeInt(crcStream.crc.value.toInt())
                trailer.flush()
                channel.force(true)
            }
        } catch (exception: InstallException) {
            throw exception
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot write installation snapshot",
                exception,
            )
        }
    }

    fun read(source: Path, limits: InstallLimits): Map<String, ByteArray> {
        try {
            if (Files.isSymbolicLink(source)) {
                throw corrupt("snapshot must not be a symbolic link")
            }
            val attributes = Files.readAttributes(
                source,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            if (!attributes.isRegularFile) {
                throw corrupt("snapshot must be a regular file")
            }
            if (attributes.size() > limits.maxSnapshotBytes) {
                throw corrupt("snapshot exceeds the ${limits.maxSnapshotBytes} byte limit")
            }
            if (attributes.size() < MAGIC.size.toLong() + TRAILER_BYTES) {
                throw corrupt("snapshot is truncated")
            }
            return FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val size = channel.size()
                if (size !in (MAGIC.size + 8L + TRAILER_BYTES)..limits.maxSnapshotBytes) {
                    throw corrupt("snapshot size is invalid")
                }
                val raw = DataInputStream(BufferedInputStream(Channels.newInputStream(channel), 64 * 1024))
                val body = SnapshotBody(raw, size - TRAILER_BYTES)
                val files = decode(DataInputStream(body), body, limits)
                val expectedTrailer = raw.readInt().toLong() and 0xFFFF_FFFFL
                if (expectedTrailer != body.crc.value) throw corrupt("snapshot checksum does not match")
                if (raw.read() != -1) throw corrupt("snapshot has trailing data")
                files
            }
        } catch (exception: InstallException) {
            throw exception
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.CORRUPT_STATE,
                "cannot read installation snapshot",
                exception,
            )
        } catch (exception: UnsupportedOperationException) {
            throw InstallException(
                InstallFailure.CORRUPT_STATE,
                "filesystem does not support safe snapshot reads",
                exception,
            )
        }
    }

    private fun decode(input: DataInputStream, body: SnapshotBody, limits: InstallLimits): Map<String, ByteArray> {
        val builder = FileSetBuilder(limits)
        var payloadRemaining = limits.maxTotalBytes
        try {
            val magic = ByteArray(MAGIC.size)
            input.readFully(magic)
            if (!magic.contentEquals(MAGIC)) throw corrupt("snapshot magic is invalid")
            val version = input.readInt()
            if (version != VERSION) throw corrupt("unsupported snapshot version $version")
            val count = input.readInt()
            if (count !in 0..limits.maxEntries) throw corrupt("snapshot entry count is invalid")
            repeat(count) {
                val pathLength = input.readInt()
                if (pathLength !in 1..limits.maxPathChars * 4 || pathLength > body.remaining) {
                    throw corrupt("snapshot path length is invalid")
                }
                val pathBytes = ByteArray(pathLength)
                input.readFully(pathBytes)
                val path = InstallSupport.decodeUtf8(pathBytes, InstallFailure.CORRUPT_STATE, "snapshot path")
                if (InstallPaths.normalizeFilePath(path, limits) != path) throw corrupt("snapshot path is ambiguous")

                val dataLength = input.readInt()
                val expectedCrc = input.readInt().toLong() and 0xFFFF_FFFFL
                if (dataLength < 0 || dataLength > limits.maxEntryBytes ||
                    dataLength > payloadRemaining || dataLength > body.remaining
                ) throw corrupt("snapshot entry length is invalid")
                payloadRemaining -= dataLength
                val data = ByteArray(dataLength)
                input.readFully(data)
                if (InstallSupport.crc32(data) != expectedCrc) throw corrupt("snapshot entry checksum does not match")
                builder.addFile(path, data)
            }
            if (body.remaining != 0L) throw corrupt("snapshot has trailing data")
        } catch (exception: InstallException) {
            if (exception.failure == InstallFailure.CORRUPT_STATE) throw exception
            throw corrupt("snapshot is malformed", exception)
        } catch (exception: EOFException) {
            throw corrupt("snapshot is truncated", exception)
        }

        if (!builder.contains("manifest.json")) throw corrupt("snapshot does not contain manifest.json")
        return builder.build()
    }

    /** A length-bounded stream that checksums only the body, excluding the four-byte trailer. */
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

    private fun corrupt(message: String, cause: Throwable? = null): InstallException =
        InstallException(InstallFailure.CORRUPT_STATE, message, cause)

    private class Crc32CountingOutputStream(
        private val delegate: OutputStream,
        private val maxBytes: Long,
    ) : OutputStream() {
        val crc = CRC32()
        private var count: Long = 0L

        override fun write(value: Int) {
            delegate.write(value)
            crc.update(value)
            count += 1
            checkLimit()
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            delegate.write(buffer, offset, length)
            crc.update(buffer, offset, length)
            count += length
            checkLimit()
        }

        override fun flush() = delegate.flush()

        override fun close() = delegate.close()

        private fun checkLimit() {
            if (count > maxBytes) {
                throw InstallException(
                    InstallFailure.LIMIT_EXCEEDED,
                    "snapshot exceeds the $maxBytes byte limit",
                )
            }
        }
    }
}
