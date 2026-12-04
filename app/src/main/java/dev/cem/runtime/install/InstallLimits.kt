package dev.cem.runtime.install

/**
 * Hard bounds applied to untrusted installation input and to persisted snapshots.
 *
 * The defaults are sized for real Chrome Web Store MV3 packages (the Phase 3.0
 * baseline is AdGuard: 31,982,744 CRX bytes, 153,764,035 expanded bytes, a
 * 24,974,893 byte largest entry and 386 entries) while still bounding every
 * allocation and every byte written to disk. Snapshots are file-backed, so
 * [maxTotalBytes] no longer needs to fit in one in-memory array.
 */
internal data class InstallLimits(
    val maxArchiveBytes: Long = 32L * 1024 * 1024,
    val maxEntryBytes: Long = 32L * 1024 * 1024,
    val maxTotalBytes: Long = 192L * 1024 * 1024,
    /**
     * Store-wide cap on the sum of committed snapshot files. This is separate
     * from the per-package [maxTotalBytes]; without it, `MAX_INSTALLS` (64) at
     * the per-package ceiling would allow an unbounded device footprint.
     */
    val maxStoreBytes: Long = 1L * 1024 * 1024 * 1024,
    val maxEntries: Int = 2_048,
    val maxPathChars: Int = 1_024,
    val maxPathComponents: Int = 64,
    val maxDirectoryDepth: Int = 16,
    val maxManifestBytes: Int = 512 * 1024,
    val maxStateBytes: Int = 64 * 1024,
    val maxKeyChars: Int = 4_096,
    val maxKeyBytes: Int = 4_096,
    val maxTextBytes: Long = 8L * 1024 * 1024,
    /** Maximum uncompressed/compressed expansion for one archive entry. */
    val maxCompressionRatio: Int = 200,
    /** Snapshots written by the Phase 1/2 in-memory format are capped separately. */
    val maxLegacySnapshotBytes: Long = 64L * 1024 * 1024,
    /** Space that must remain available while a snapshot is being written. */
    val minFreeDiskBytes: Long = 16L * 1024 * 1024,
    /** Maximum installations represented in one private store backup. */
    val maxBackupInstallations: Int = 64,
    /**
     * Bound for one complete backup stream, including metadata and checksums.
     * This permits a backup at the committed-store cap plus bounded state and
     * framing overhead for every installation.
     */
    val maxBackupBytes: Long = run {
        val overhead = maxBackupInstallations.toLong() * (maxStateBytes.toLong() + 76L) + 48L
        maxStoreBytes.coerceAtMost(Long.MAX_VALUE - overhead) + overhead
    },
) {
    init {
        require(maxArchiveBytes > 0L) { "maxArchiveBytes must be positive" }
        require(maxEntryBytes > 0L) { "maxEntryBytes must be positive" }
        require(maxTotalBytes > 0L) { "maxTotalBytes must be positive" }
        require(maxEntryBytes <= maxTotalBytes) { "maxEntryBytes must not exceed maxTotalBytes" }
        require(maxStoreBytes > 0L) { "maxStoreBytes must be positive" }
        require(maxEntryBytes <= Int.MAX_VALUE.toLong() - 8L) {
            "maxEntryBytes must be addressable as a single array"
        }
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxPathChars > 0) { "maxPathChars must be positive" }
        require(maxPathComponents > 0) { "maxPathComponents must be positive" }
        require(maxDirectoryDepth > 0) { "maxDirectoryDepth must be positive" }
        require(maxEntries <= 1_000_000) { "maxEntries is too large" }
        require(maxPathChars <= 1_000_000) { "maxPathChars is too large" }
        require(maxManifestBytes <= maxEntryBytes) {
            "maxManifestBytes must not exceed maxEntryBytes"
        }
        require(maxStateBytes > 0) { "maxStateBytes must be positive" }
        require(maxKeyChars > 0) { "maxKeyChars must be positive" }
        require(maxKeyBytes > 0) { "maxKeyBytes must be positive" }
        require(maxTextBytes > 0L) { "maxTextBytes must be positive" }
        require(maxCompressionRatio > 0) { "maxCompressionRatio must be positive" }
        require(maxLegacySnapshotBytes > 0L) { "maxLegacySnapshotBytes must be positive" }
        require(maxLegacySnapshotBytes <= Int.MAX_VALUE.toLong() / 2L) {
            "maxLegacySnapshotBytes is too large for the in-memory legacy reader"
        }
        require(maxBackupInstallations > 0) { "maxBackupInstallations must be positive" }
        require(maxBackupInstallations <= 1_000_000) { "maxBackupInstallations is too large" }
        require(maxBackupBytes >= 48L) { "maxBackupBytes is too small for a backup header" }
        require(minFreeDiskBytes >= 0L) { "minFreeDiskBytes must not be negative" }
        require(maxIndexBytes <= Int.MAX_VALUE.toLong()) {
            "snapshot index does not fit in a single array"
        }
    }

    /**
     * Upper bound for the trailing snapshot index: entry count plus, per entry,
     * path length, path bytes, offset, length and SHA-256.
     */
    val maxIndexBytes: Long
        get() = 8L +
            maxEntries.toLong() * (4L + maxPathChars.toLong() * 4L + 44L)

    /** Upper bound for a disk-backed snapshot file. */
    val maxSnapshotBytes: Long
        get() = 16L + maxTotalBytes + maxIndexBytes + 16L
}
