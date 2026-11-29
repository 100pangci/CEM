package dev.cem.runtime.install

/**
 * Hard bounds applied to untrusted installation input and to persisted snapshots.
 *
 * The defaults are deliberately small. A Phase 1 extension is expected to contain
 * a manifest and a handful of content scripts, not a browser-sized payload.
 */
internal data class InstallLimits(
    val maxArchiveBytes: Long = 32L * 1024 * 1024,
    val maxEntryBytes: Long = 8L * 1024 * 1024,
    val maxTotalBytes: Long = 16L * 1024 * 1024,
    val maxEntries: Int = 2_048,
    val maxPathChars: Int = 1_024,
    val maxPathComponents: Int = 64,
    val maxDirectoryDepth: Int = 16,
    val maxManifestBytes: Int = 512 * 1024,
    val maxStateBytes: Int = 64 * 1024,
    val maxKeyChars: Int = 4_096,
    val maxKeyBytes: Int = 4_096,
    val maxTextBytes: Long = 8L * 1024 * 1024,
) {
    init {
        require(maxArchiveBytes > 0L) { "maxArchiveBytes must be positive" }
        require(maxEntryBytes > 0L) { "maxEntryBytes must be positive" }
        require(maxTotalBytes > 0L) { "maxTotalBytes must be positive" }
        require(maxEntryBytes <= maxTotalBytes) { "maxEntryBytes must not exceed maxTotalBytes" }
        require(maxTotalBytes <= Int.MAX_VALUE.toLong() / 2) {
            "maxTotalBytes is too large for an in-memory snapshot"
        }
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxPathChars > 0) { "maxPathChars must be positive" }
        require(maxPathComponents > 0) { "maxPathComponents must be positive" }
        require(maxDirectoryDepth > 0) { "maxDirectoryDepth must be positive" }
        require(maxEntries <= 1_000_000) { "maxEntries is too large" }
        require(maxPathChars <= 1_000_000) { "maxPathChars is too large" }
        require(
            maxTotalBytes +
                maxEntries.toLong() * (maxPathChars.toLong() * 4L + 16L) +
                4_096L <= Int.MAX_VALUE.toLong(),
        ) {
            "combined snapshot limits exceed a single in-memory snapshot"
        }
        require(maxManifestBytes <= maxEntryBytes) {
            "maxManifestBytes must not exceed maxEntryBytes"
        }
        require(maxStateBytes > 0) { "maxStateBytes must be positive" }
        require(maxKeyChars > 0) { "maxKeyChars must be positive" }
        require(maxKeyBytes > 0) { "maxKeyBytes must be positive" }
        require(maxTextBytes > 0L) { "maxTextBytes must be positive" }
    }

    /**
     * Upper bound for a sealed snapshot file: payload bytes plus worst-case path
     * and framing overhead. The per-entry and total limits are enforced separately.
     */
    val maxSnapshotBytes: Long
        get() = maxTotalBytes +
            maxEntries.toLong() * (maxPathChars.toLong() * 4L + 16L) +
            4_096L
}
