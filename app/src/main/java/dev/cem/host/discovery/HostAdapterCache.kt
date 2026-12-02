package dev.cem.host.discovery

internal data class CachedResolution(
    val resolution: HostAdapterResolution,
    val hit: Boolean,
)

/**
 * Bounded, thread-safe cache for build resolution. Keys include the package/split/loader facts, so a
 * Chrome update, signer change, ABI change, or late split loader cannot reuse a stale result.
 */
internal class HostAdapterCache(
    private val maxEntries: Int = 8,
    private val ttlNanos: Long = 5 * 60 * 1_000_000_000L,
    private val clock: () -> Long = System::nanoTime,
) {
    init {
        require(maxEntries > 0)
        require(ttlNanos > 0L)
    }

    private data class Entry(val resolution: HostAdapterResolution, val expiresAt: Long)

    private val entries = object : LinkedHashMap<ChromeBuildFingerprint, Entry>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ChromeBuildFingerprint, Entry>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun resolve(
        key: ChromeBuildFingerprint,
        compute: () -> HostAdapterResolution,
    ): CachedResolution {
        val now = clock()
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAt <= now) iterator.remove()
        }
        entries[key]?.let { return CachedResolution(it.resolution, hit = true) }
        val resolution = compute()
        entries[key] = Entry(resolution, now + ttlNanos)
        return CachedResolution(resolution, hit = false)
    }

    @Synchronized
    fun size(): Int = entries.size
}
