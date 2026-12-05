package dev.cem.host.discovery

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AdaptiveHostEngineTest {
    private val target = ChromeBuildTarget("159.0.1.1", 159001001L, HostAdapterCatalog.SIGNER_SHA256)
    private val fingerprint = "ab".repeat(32)

    private fun profile(): AdapterProfile = AdapterProfile(
        target = target,
        menu = HostAdapterCatalog.menuProfile("158.0.8127.107", 812710704L)!!,
        host = HostAnchorProfile(hostIdClass = "wsb", tabDestroy = TabDestroyShape.BOOL_TO_INT),
        evidence = BuildEvidence.ADAPTED,
    )

    private fun tempDir(): File = Files.createTempDirectory("cem-anchors-test").toFile()

    @Test
    fun cacheRoundTripsAnAdaptedProfile() {
        val dir = tempDir()
        AdaptiveAnchorCache(dir).store(profile(), fingerprint)
        val loaded = AdaptiveAnchorCache(dir).load(target, fingerprint)
        assertNotNull(loaded)
        assertEquals(BuildEvidence.ADAPTED, loaded!!.profile.evidence)
        assertEquals(profile().menu, loaded.profile.menu)
        assertEquals(profile().host, loaded.profile.host)
    }

    @Test
    fun cacheCarriesCoverageSoACacheHitStillReportsDomains() {
        val dir = tempDir()
        val coverage = "menu=READY;host=READY;execution=READY"
        AdaptiveAnchorCache(dir).store(profile(), fingerprint, coverage)
        val loaded = AdaptiveAnchorCache(dir).load(target, fingerprint)
        assertEquals(coverage, loaded!!.coverage)

        // A cache written without coverage stays valid; a hit reports an empty coverage.
        val bareDir = tempDir()
        AdaptiveAnchorCache(bareDir).store(profile(), fingerprint)
        val bare = AdaptiveAnchorCache(bareDir).load(target, fingerprint)
        assertNotNull(bare)
        assertEquals("", bare!!.coverage)
    }

    @Test
    fun cacheIsKeyedByResolverVersionDexAndSigner() {
        val dir = tempDir()
        AdaptiveAnchorCache(dir).store(profile(), fingerprint)
        assertNull(AdaptiveAnchorCache(dir).load(target, "cd".repeat(32)))
        assertNull(AdaptiveAnchorCache(dir).load(target.copy(versionCode = 159001002L), fingerprint))
        assertNull(AdaptiveAnchorCache(dir).load(target.copy(signerSha256 = "ef".repeat(32)), fingerprint))
        assertNull(AdaptiveAnchorCache(dir).load(target, null))
        assertNotNull(AdaptiveAnchorCache(dir).load(target, fingerprint))
    }

    @Test
    fun corruptOrForeignEntriesAreIgnored() {
        val dir = tempDir()
        val cache = AdaptiveAnchorCache(dir)
        val file = cache.fileFor(target, fingerprint)!!
        dir.mkdirs()
        file.writeText("{not json")
        assertNull(cache.load(target, fingerprint))

        file.writeText("""{"schema":1,"resolverVersion":999}""")
        assertNull(cache.load(target, fingerprint))
    }

    @Test
    fun entriesArePrunedToTheBound() {
        val dir = tempDir()
        val cache = AdaptiveAnchorCache(dir, maxEntries = 2)
        repeat(5) { index ->
            cache.store(profile(), (index.toString().repeat(64)).take(64))
        }
        val files = dir.listFiles { file -> file.isFile && file.name.startsWith("anchors-") }.orEmpty()
        assertTrue("entries=${files.size}", files.size <= 2)
    }

    @Test
    fun bindingExportCarriesEveryAnchorForTheOfflineCompare() {
        val set = AnchorResolver.resolve(FakeClassGraph(), versionName = "159.0.1.1", versionCode = 1L)
        val json = Json.parseToJsonElement(AnchorExport.toJson(set)).jsonObject
        assertEquals("1.0", json["schema_version"]!!.jsonPrimitive.content)
        assertEquals(
            AnchorResolver.VERSION,
            json["tool"]!!.jsonObject["resolverVersion"]!!.jsonPrimitive.int,
        )
        val bindings = json["bindings"]!!.jsonObject
        for (id in AnchorId.entries) {
            assertTrue(id.wireName, bindings.containsKey(id.wireName))
            val binding = bindings[id.wireName]!!.jsonObject
            assertFalse(id.wireName, binding["resolved"]!!.jsonPrimitive.boolean)
            assertTrue(id.wireName, binding.containsKey("failure"))
        }
    }

    @Test
    fun menuProfileIsRefusedWhenAnyMenuAnchorIsUnresolved() {
        val set = AnchorResolver.resolve(FakeClassGraph(), versionName = "159.0.1.1", versionCode = 1L)
        assertNull(AnchorProfileBuilder.menuProfile(set))
        assertNull(AnchorProfileBuilder.hostProfile(set))
        assertNull(AnchorProfileBuilder.profile(set, target))
    }
}
