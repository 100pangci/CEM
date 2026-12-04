package dev.cem.host.discovery

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Hashes only the DEX payloads that contain the Java structures used by Adaptive Host. APKs are
 * streamed and every archive, entry scan, and inflated DEX payload has a fixed upper bound.
 */
internal class ChromeDexFingerprinter(
    private val maxApkCount: Int = MAX_APK_COUNT,
    private val maxArchiveBytes: Long = MAX_ARCHIVE_BYTES,
    private val maxTotalArchiveBytes: Long = MAX_TOTAL_ARCHIVE_BYTES,
    private val maxZipEntriesPerArchive: Int = MAX_ZIP_ENTRIES_PER_ARCHIVE,
    private val maxDexEntriesPerArchive: Int = MAX_DEX_ENTRIES_PER_ARCHIVE,
    private val maxDexEntryBytes: Long = MAX_DEX_ENTRY_BYTES,
    private val maxTotalDexBytes: Long = MAX_TOTAL_DEX_BYTES,
) {
    init {
        require(maxApkCount > 0)
        require(maxArchiveBytes > 0L)
        require(maxTotalArchiveBytes > 0L)
        require(maxZipEntriesPerArchive > 0)
        require(maxDexEntriesPerArchive > 0)
        require(maxDexEntryBytes > 0L)
        require(maxTotalDexBytes > 0L)
    }

    /** Returns null when the installed APK set cannot be fingerprinted within the fixed limits. */
    fun fingerprint(baseApk: File, splitApks: List<Pair<String, File>>): String? = try {
        fingerprintChecked(baseApk, splitApks)
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    }

    private fun fingerprintChecked(baseApk: File, splitApks: List<Pair<String, File>>): String? {
        if (splitApks.size + 1 > maxApkCount) return null
        val splitNames = splitApks.map { it.first }
        if (splitNames.any { it.isBlank() || it.length > MAX_SPLIT_NAME_CHARS || it == BASE_APK_NAME }) return null
        if (splitNames.distinct().size != splitNames.size) return null

        val apks = buildList {
            add(BASE_APK_NAME to baseApk)
            addAll(splitApks.sortedBy { it.first })
        }
        val fingerprint = MessageDigest.getInstance(SHA_256)
        fingerprint.update(FINGERPRINT_VERSION.toByteArray(Charsets.UTF_8))
        updateInt(fingerprint, apks.size)

        var totalArchiveBytes = 0L
        var totalDexBytes = 0L
        var foundDex = false
        for ((apkName, apkFile) in apks) {
            if (!apkFile.isFile || !apkFile.canRead()) return null
            val archiveBytes = apkFile.length()
            if (archiveBytes <= 0L || archiveBytes > maxArchiveBytes) return null
            if (archiveBytes > maxTotalArchiveBytes - totalArchiveBytes) return null
            totalArchiveBytes += archiveBytes
            val modifiedBefore = apkFile.lastModified()

            updateString(fingerprint, apkName)
            val archiveDex = try {
                ZipFile(apkFile).use { zip ->
                    val entries = ArrayList<ZipEntry>()
                    val names = HashSet<String>()
                    val enumeration = zip.entries()
                    var scannedEntries = 0
                    while (enumeration.hasMoreElements()) {
                        val entry = enumeration.nextElement()
                        scannedEntries++
                        if (scannedEntries > maxZipEntriesPerArchive) return null
                        if (!entry.isDirectory && DEX_ENTRY.matches(entry.name)) {
                            if (!names.add(entry.name) || entries.size >= maxDexEntriesPerArchive) return null
                            if (entry.size == 0L || entry.size > maxDexEntryBytes) return null
                            entries.add(entry)
                        }
                    }
                    entries.sortBy { it.name }
                    updateInt(fingerprint, entries.size)
                    var apkDexBytes = 0L
                    for (entry in entries) {
                        val hashed = hashEntry(zip, entry, totalDexBytes + apkDexBytes) ?: return null
                        apkDexBytes += hashed.byteCount
                        updateString(fingerprint, entry.name)
                        updateLong(fingerprint, hashed.byteCount)
                        fingerprint.update(hashed.sha256)
                    }
                    apkDexBytes
                }
            } catch (_: Exception) {
                return null
            } catch (_: LinkageError) {
                return null
            }

            if (apkFile.length() != archiveBytes || apkFile.lastModified() != modifiedBefore) return null
            if (archiveDex > maxTotalDexBytes - totalDexBytes) return null
            totalDexBytes += archiveDex
            if (archiveDex > 0L) foundDex = true
        }
        if (!foundDex) return null
        return fingerprint.digest().toHex()
    }

    private fun hashEntry(zip: ZipFile, entry: ZipEntry, currentDexBytes: Long): HashedDex? {
        val digest = MessageDigest.getInstance(SHA_256)
        var byteCount = 0L
        var zeroLengthReads = 0
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        zip.getInputStream(entry).use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) {
                    zeroLengthReads++
                    if (zeroLengthReads > MAX_ZERO_LENGTH_READS) return null
                    continue
                }
                zeroLengthReads = 0
                val bytesRead = count.toLong()
                if (bytesRead > maxDexEntryBytes - byteCount || bytesRead > maxTotalDexBytes - currentDexBytes - byteCount) {
                    return null
                }
                byteCount += bytesRead
                digest.update(buffer, 0, count)
            }
        }
        if (byteCount == 0L || (entry.size >= 0L && byteCount != entry.size)) return null
        return HashedDex(byteCount, digest.digest())
    }

    private data class HashedDex(val byteCount: Long, val sha256: ByteArray)

    private fun updateString(digest: MessageDigest, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        updateInt(digest, bytes.size)
        digest.update(bytes)
    }

    private fun updateInt(digest: MessageDigest, value: Int) {
        digest.update((value ushr 24).toByte())
        digest.update((value ushr 16).toByte())
        digest.update((value ushr 8).toByte())
        digest.update(value.toByte())
    }

    private fun updateLong(digest: MessageDigest, value: Long) {
        for (shift in 56 downTo 0 step 8) digest.update((value ushr shift).toByte())
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val SHA_256 = "SHA-256"
        const val FINGERPRINT_VERSION = "cem-chrome-dex-v1"
        const val BASE_APK_NAME = "base"
        const val MAX_SPLIT_NAME_CHARS = 128
        const val MAX_ZERO_LENGTH_READS = 3
        const val STREAM_BUFFER_BYTES = 16 * 1024

        const val MAX_APK_COUNT = 64
        const val MAX_ARCHIVE_BYTES = 256L * 1024L * 1024L
        const val MAX_TOTAL_ARCHIVE_BYTES = 512L * 1024L * 1024L
        const val MAX_ZIP_ENTRIES_PER_ARCHIVE = 50_000
        const val MAX_DEX_ENTRIES_PER_ARCHIVE = 128
        const val MAX_DEX_ENTRY_BYTES = 128L * 1024L * 1024L
        const val MAX_TOTAL_DEX_BYTES = 256L * 1024L * 1024L

        val DEX_ENTRY = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")
    }
}
