package dev.cem.host.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostAdapterCacheTest {
    private var now = 1_000_000L
    private val cache = HostAdapterCache(
        maxEntries = 2,
        ttlNanos = 1_000L,
        clock = { now },
    )
    private var computations = 0

    private fun key(versionCode: Long, loadable: Boolean = true) = ChromeBuildFingerprint(
        packageName = HostAdapterCatalog.PACKAGE,
        versionName = "158.0.8127.107",
        versionCode = versionCode,
        signerSha256 = HostAdapterCatalog.SIGNER_SHA256,
        abi = HostAdapterCatalog.ARM64,
        sdkInt = HostAdapterCatalog.VERIFIED_SDK,
        is64Bit = true,
        splits = listOf("chrome"),
        dexFingerprintSha256 = "42".repeat(32),
        chromeSplitLoadable = loadable,
    )

    private fun compute() = HostAdapterResolution.unavailable(ResolutionError.NONE, CacheState.MISS)

    private fun resolve(key: ChromeBuildFingerprint): CachedResolution {
        val result = cache.resolve(key) {
            computations++
            compute()
        }
        return result
    }

    @Test
    fun firstResolveMissesAndSecondHits() {
        val first = resolve(key(812710704L))
        val second = resolve(key(812710704L))
        assertFalse(first.hit)
        assertTrue(second.hit)
        assertEquals(1, computations)
    }

    @Test
    fun loaderAvailabilityIsPartOfTheKey() {
        assertFalse(resolve(key(812710704L, loadable = true)).hit)
        assertFalse(resolve(key(812710704L, loadable = false)).hit)
        assertEquals(2, computations)
    }

    @Test
    fun expiredEntriesAreRecomputed() {
        assertFalse(resolve(key(812710704L)).hit)
        now += 1_000L
        assertFalse(resolve(key(812710704L)).hit)
        assertEquals(2, computations)
    }

    @Test
    fun cacheIsBoundedAndEvictsLeastRecentlyUsed() {
        val first = key(812704204L)
        val second = key(812710704L)
        val third = key(812799904L)
        resolve(first)
        resolve(second)
        assertTrue(resolve(first).hit) // first is now most recently used
        resolve(third) // evicts second
        assertEquals(2, cache.size())
        assertTrue(resolve(first).hit)
        assertFalse(resolve(second).hit)
        assertFalse(resolve(third).hit)
        assertEquals(2, cache.size())
    }
}
