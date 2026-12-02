package dev.cem.runtime.install

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Immutable, bounded view over one extension payload.
 *
 * A snapshot never exposes a path to the extension's own code. Callers only pass
 * logical payload paths; each read is normalised, bounds-checked and, for the
 * file-backed format, verified against its per-entry SHA-256 before any bytes
 * are returned.
 *
 * The per-entry SHA-256 detects corrupted or partially written snapshot bytes.
 * It is not an authenticity proof: CRX3 verification and [VerifiedRelease] are
 * the release-authenticity boundary, and an unsigned ZIP has no release proof.
 */
internal interface ResourceSnapshot {
    val entryCount: Int
    val totalBytes: Long

    /** True only for the pre-Phase-3 in-memory `CEMSNAP1` format. */
    val legacyFormat: Boolean

    fun paths(): Set<String>
    fun contains(path: String): Boolean

    /** Returns the declared byte length without reading the entry, or null if absent. */
    fun sizeOf(path: String): Long?

    /** Reads one entry. Missing paths and invalid paths fail with [InstallFailure.NOT_FOUND]/[InstallFailure.INVALID_PATH]. */
    fun read(path: String): ByteArray

    /**
     * Best-effort bounded lookup for untrusted manifest metadata such as icon
     * paths. Returns null when the path is invalid, absent or larger than
     * [maxBytes]; corruption still fails loudly.
     */
    fun readBounded(path: String, maxBytes: Long): ByteArray?

    /** Reads and UTF-8 decodes one entry under the shared text limit. */
    fun readText(path: String): String
}

internal data class SnapshotEntry(
    val path: String,
    val offset: Long,
    val length: Int,
    /** SHA-256 over the exact stored payload bytes. */
    val sha256: ByteArray,
)

internal data class SnapshotIndex(
    val entries: Map<String, SnapshotEntry>,
    val fileSize: Long,
)

/** Snapshot whose payload lives in one immutable file and is read on demand. */
internal class FileResourceSnapshot internal constructor(
    private val source: Path,
    private val index: SnapshotIndex,
    private val limits: InstallLimits,
) : ResourceSnapshot {
    override val entryCount: Int
        get() = index.entries.size

    override val totalBytes: Long
        get() = index.entries.values.sumOf { it.length.toLong() }

    override val legacyFormat: Boolean
        get() = false

    override fun paths(): Set<String> = index.entries.keys

    override fun contains(path: String): Boolean {
        val normalized = normalizeOrNull(path) ?: return false
        return index.entries.containsKey(normalized)
    }

    override fun sizeOf(path: String): Long? {
        val normalized = normalizeOrNull(path) ?: return null
        return index.entries[normalized]?.length?.toLong()
    }

    override fun read(path: String): ByteArray {
        val normalized = InstallPaths.normalizeFilePath(path, limits)
        val entry = index.entries[normalized] ?: throw InstallException(
            InstallFailure.NOT_FOUND,
            "file is not part of this extension",
        )
        return readEntry(entry)
    }

    override fun readBounded(path: String, maxBytes: Long): ByteArray? {
        val normalized = normalizeOrNull(path) ?: return null
        val entry = index.entries[normalized] ?: return null
        if (entry.length.toLong() > maxBytes) return null
        return readEntry(entry)
    }

    override fun readText(path: String): String {
        val normalized = InstallPaths.normalizeFilePath(path, limits)
        val entry = index.entries[normalized] ?: throw InstallException(
            InstallFailure.NOT_FOUND,
            "file is not part of this extension",
        )
        if (entry.length.toLong() > limits.maxTextBytes) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "file exceeds the ${limits.maxTextBytes} byte text limit",
            )
        }
        return InstallSupport.decodeUtf8(
            readEntry(entry),
            InstallFailure.INVALID_TEXT,
            "extension file",
        )
    }

    private fun readEntry(entry: SnapshotEntry): ByteArray {
        if (entry.length < 0 || entry.length.toLong() > limits.maxEntryBytes) {
            throw corrupt("snapshot entry length is invalid")
        }
        try {
            FileChannel.open(
                source,
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS,
            ).use { channel ->
                if (channel.size() != index.fileSize) {
                    throw corrupt("snapshot file changed after it was opened")
                }
                if (entry.sha256.size != SHA256_BYTES) {
                    throw corrupt("snapshot entry hash is invalid")
                }
                channel.position(entry.offset)
                val bytes = ByteArray(entry.length)
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) < 0) throw corrupt("snapshot entry is truncated")
                }
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                if (!MessageDigest.isEqual(digest, entry.sha256)) {
                    throw corrupt("snapshot entry hash does not match")
                }
                return bytes
            }
        } catch (exception: InstallException) {
            throw exception
        } catch (exception: IOException) {
            throw corrupt("cannot read installation snapshot", exception)
        } catch (exception: UnsupportedOperationException) {
            throw corrupt("filesystem does not support safe snapshot reads", exception)
        }
    }

    private fun normalizeOrNull(path: String): String? = try {
        InstallPaths.normalizeFilePath(path, limits)
    } catch (_: InstallException) {
        null
    }

    private fun corrupt(message: String, cause: Throwable? = null): InstallException =
        InstallException(InstallFailure.CORRUPT_STATE, message, cause)

    private companion object {
        const val SHA256_BYTES = 32
    }
}

/** Read-only look-alike used for legacy Phase 1/2 in-memory snapshots. */
internal class MemoryResourceSnapshot(
    private val files: Map<String, ByteArray>,
    private val limits: InstallLimits,
) : ResourceSnapshot {
    override val entryCount: Int
        get() = files.size

    override val totalBytes: Long
        get() = files.values.sumOf { it.size.toLong() }

    override val legacyFormat: Boolean
        get() = true

    override fun paths(): Set<String> = files.keys

    override fun contains(path: String): Boolean {
        val normalized = normalizeOrNull(path) ?: return false
        return files.containsKey(normalized)
    }

    override fun sizeOf(path: String): Long? {
        val normalized = normalizeOrNull(path) ?: return null
        return files[normalized]?.size?.toLong()
    }

    override fun read(path: String): ByteArray {
        val normalized = InstallPaths.normalizeFilePath(path, limits)
        return files[normalized] ?: throw InstallException(
            InstallFailure.NOT_FOUND,
            "file is not part of this extension",
        )
    }

    override fun readBounded(path: String, maxBytes: Long): ByteArray? {
        val normalized = normalizeOrNull(path) ?: return null
        val bytes = files[normalized] ?: return null
        return if (bytes.size.toLong() <= maxBytes) bytes else null
    }

    override fun readText(path: String): String {
        val normalized = InstallPaths.normalizeFilePath(path, limits)
        val bytes = files[normalized] ?: throw InstallException(
            InstallFailure.NOT_FOUND,
            "file is not part of this extension",
        )
        if (bytes.size.toLong() > limits.maxTextBytes) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "file exceeds the ${limits.maxTextBytes} byte text limit",
            )
        }
        return InstallSupport.decodeUtf8(bytes, InstallFailure.INVALID_TEXT, "extension file")
    }

    private fun normalizeOrNull(path: String): String? = try {
        InstallPaths.normalizeFilePath(path, limits)
    } catch (_: InstallException) {
        null
    }
}
