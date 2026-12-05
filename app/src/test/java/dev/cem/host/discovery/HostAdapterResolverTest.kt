package dev.cem.host.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostAdapterResolverTest {
    private fun observation(
        versionName: String = "158.0.8127.107",
        versionCode: Long = 812710704L,
        signer: String? = HostAdapterCatalog.SIGNER_SHA256,
        abi: String = HostAdapterCatalog.ARM64,
        sdkInt: Int = HostAdapterCatalog.VERIFIED_SDK,
        is64Bit: Boolean = true,
        splits: List<String> = listOf("chrome", "config.en", "config.zh", "on_demand"),
    ) = ChromeBuildObservation(
        packageName = HostAdapterCatalog.PACKAGE,
        versionName = versionName,
        versionCode = versionCode,
        signerSha256 = signer,
        abi = abi,
        sdkInt = sdkInt,
        is64Bit = is64Bit,
        splitNames = splits,
        dexFingerprintSha256 = "42".repeat(32),
        chromeSplitLoadable = false,
    )

    @Test
    fun resolvesTheVerifiedBuildAndReportsBothAxes() {
        val resolver = HostAdapterResolver(ChromeBuildReader { observation(versionName = "158.0.8127.42", versionCode = 812704204L) })
        val result = resolver.resolve(chromeSplitLoadable = true)

        assertEquals(AdapterState.SUPPORTED, result.states.host)
        assertEquals(AdapterState.SUPPORTED, result.states.menu)
        assertEquals(ExecutionState.GATED, result.states.execution)
        assertEquals(AdapterEvidence.VERIFIED, result.evidence)
        assertEquals(ResolutionError.NONE, result.error)
        assertEquals(HostAdapterCatalog.ADAPTER_ID, result.adapterId)
        assertEquals("158.0.8127.42/812704204", result.profile?.profileId)
        assertEquals(CacheState.MISS, result.cache)
        assertNotNull(result.build)
        assertEquals("tsb", requireNotNull(result.hostProfile).hostIdClass)
        assertEquals(TabDestroyShape.BOOL_TO_INT, requireNotNull(result.hostProfile).tabDestroy)
    }

    @Test
    fun resolvesTheUpdatedBuildWithItsOwnAuditedAnchors() {
        val resolver = HostAdapterResolver(ChromeBuildReader { observation() })
        val result = resolver.resolve(chromeSplitLoadable = true)

        assertEquals(AdapterState.SUPPORTED, result.states.host)
        assertEquals(AdapterState.SUPPORTED, result.states.menu)
        assertEquals(AdapterEvidence.AUDITED, result.evidence)
        val menu = requireNotNull(result.menuProfile)
        assertEquals("rgh", menu.menuActionParam)
        assertEquals("dyf", menu.modelList)
        assertEquals("cyf", menu.listItem)
        assertEquals("bvl", menu.buildBaseReturn)
        val host = requireNotNull(result.hostProfile)
        assertEquals("wsb", host.hostIdClass)
        assertEquals(TabDestroyShape.BOOL_TO_INT, host.tabDestroy)
    }

    @Test
    fun hostAndMenuSupportAreIndependent() {
        // Same audited build and signed package, but the runtime ABI is not the verified ARM64 set.
        val resolver = HostAdapterResolver(ChromeBuildReader { observation(abi = "x86_64") })
        val result = resolver.resolve(chromeSplitLoadable = true)

        assertEquals(AdapterState.UNSUPPORTED, result.states.host)
        assertEquals(AdapterState.SUPPORTED, result.states.menu)
        assertEquals(ResolutionError.ABI_MISMATCH, result.error)
        assertNull(result.adapterId)
        assertNotNull(result.menuProfile)
    }

    @Test
    fun missingSplitLoaderBlocksMenuWithoutPretendingTheBuildIsUnknown() {
        val resolver = HostAdapterResolver(ChromeBuildReader { observation() })
        val result = resolver.resolve(chromeSplitLoadable = false)

        assertEquals(AdapterState.UNSUPPORTED, result.states.menu)
        assertEquals(AdapterState.UNSUPPORTED, result.states.host)
        assertEquals(ResolutionError.SPLIT_MISSING, result.error)
        assertNotNull(result.profile)
        assertEquals(ExecutionState.GATED, result.states.execution)
    }

    @Test
    fun unknownVersionSignerAndEnvironmentFailClosed() {
        // An unknown but loadable build is scannable: it reports ADAPT_PENDING until the
        // background engine proves a structural profile, never an invented adapter.
        val unknownVersion = HostAdapterResolver(
            ChromeBuildReader { observation(versionName = "158.0.9999.1", versionCode = 812799904L) },
        ).resolve(chromeSplitLoadable = true)
        assertEquals(ResolutionError.ADAPT_PENDING, unknownVersion.error)
        assertNull(unknownVersion.profile)
        assertEquals(AdapterState.UNSUPPORTED, unknownVersion.states.menu)

        val wrongSigner = HostAdapterResolver(
            ChromeBuildReader { observation(signer = "00".repeat(32)) },
        ).resolve(chromeSplitLoadable = true)
        assertEquals(ResolutionError.SIGNER_MISMATCH, wrongSigner.error)
        assertNull(wrongSigner.profile)
        assertNull(wrongSigner.adapterId)

        val noSigner = HostAdapterResolver(ChromeBuildReader { observation(signer = null) })
            .resolve(chromeSplitLoadable = true)
        assertEquals(ResolutionError.SIGNER_MISMATCH, noSigner.error)

        val sdkMismatch = HostAdapterResolver(ChromeBuildReader { observation(sdkInt = 36) })
            .resolve(chromeSplitLoadable = true)
        assertEquals(ResolutionError.SDK_MISMATCH, sdkMismatch.error)
        assertEquals(AdapterState.SUPPORTED, sdkMismatch.states.menu)
    }

    @Test
    fun dexContentIsPartOfTheCacheIdentity() {
        var current = observation()
        val resolver = HostAdapterResolver(ChromeBuildReader { current })

        val first = resolver.resolve(chromeSplitLoadable = true)
        val second = resolver.resolve(chromeSplitLoadable = true)
        assertEquals(CacheState.MISS, first.cache)
        assertEquals(CacheState.HIT, second.cache)

        current = current.copy(dexFingerprintSha256 = "43".repeat(32))
        val changedContent = resolver.resolve(chromeSplitLoadable = true)
        assertEquals(CacheState.MISS, changedContent.cache)
        assertEquals(first.states, changedContent.states)
        assertEquals(first.evidence, changedContent.evidence)
    }

    @Test
    fun missingDexFingerprintBypassesCacheAndKeepsResolutionAxesIndependent() {
        val resolver = HostAdapterResolver(
            ChromeBuildReader { observation().copy(dexFingerprintSha256 = null) },
        )
        val first = resolver.resolve(chromeSplitLoadable = true)
        val second = resolver.resolve(chromeSplitLoadable = true)

        assertEquals(CacheState.BYPASS, first.cache)
        assertEquals(CacheState.BYPASS, second.cache)
        assertEquals(AdapterState.SUPPORTED, first.states.host)
        assertEquals(AdapterState.SUPPORTED, first.states.menu)
        assertEquals(ExecutionState.GATED, first.states.execution)
        assertEquals(AdapterEvidence.AUDITED, first.evidence)
    }

    @Test
    fun readerFailuresAndMissingPackagesBypassTheCache() {
        val failed = HostAdapterResolver(ChromeBuildReader { throw IllegalStateException("read") })
            .resolve(chromeSplitLoadable = true)
        assertEquals(ResolutionError.READER_FAILED, failed.error)
        assertEquals(CacheState.BYPASS, failed.cache)
        assertEquals(ExecutionState.UNAVAILABLE, failed.states.execution)

        val missing = HostAdapterResolver(ChromeBuildReader { null }).resolve(chromeSplitLoadable = true)
        assertEquals(ResolutionError.NOT_INSTALLED, missing.error)
        assertEquals(CacheState.BYPASS, missing.cache)
        assertEquals(AdapterState.UNSUPPORTED, missing.states.host)
    }

    @Test
    fun executionIsNeverGrantedByAdapterSupport() {
        assertFalse(ExecutionState.entries.any { it.wireName == "SUPPORTED" })
        val supported = HostAdapterResolver(ChromeBuildReader { observation() }).resolve(chromeSplitLoadable = true)
        assertEquals(ExecutionState.GATED, supported.states.execution)
    }

    private fun adaptedProfile(versionName: String = "159.0.1.1", versionCode: Long = 159001001L): AdapterProfile {
        val menu = HostAdapterCatalog.menuProfile("158.0.8127.107", 812710704L)!!
        return AdapterProfile(
            target = ChromeBuildTarget(versionName, versionCode, HostAdapterCatalog.SIGNER_SHA256),
            menu = menu,
            host = HostAnchorProfile(hostIdClass = "wsb", tabDestroy = TabDestroyShape.BOOL_TO_INT),
            evidence = BuildEvidence.ADAPTED,
        )
    }

    @Test
    fun knownBuildsNeverUseTheAdaptiveFallback() {
        var asked = 0
        val resolver = HostAdapterResolver(
            ChromeBuildReader { observation() },
            adapted = { asked++; adaptedProfile() },
        )
        val result = resolver.resolve(chromeSplitLoadable = true)
        assertEquals(AdapterEvidence.AUDITED, result.evidence)
        assertEquals(0, asked)
    }

    @Test
    fun unknownBuildUsesAStoredAdaptiveProfile() {
        val unknown = observation(versionName = "159.0.1.1", versionCode = 159001001L)
        val resolver = HostAdapterResolver(
            ChromeBuildReader { unknown },
            adapted = { fingerprint ->
                if (fingerprint.versionCode == 159001001L) adaptedProfile() else null
            },
        )
        val result = resolver.resolve(chromeSplitLoadable = true)
        assertEquals(AdapterEvidence.ADAPTED, result.evidence)
        assertEquals(AdapterState.SUPPORTED, result.states.menu)
        assertEquals(AdapterState.SUPPORTED, result.states.host)
        assertEquals(ExecutionState.GATED, result.states.execution)
        assertEquals(ResolutionError.NONE, result.error)
        assertEquals("159.0.1.1/159001001", result.profile?.profileId)
    }

    @Test
    fun unknownBuildWithoutAProfileReportsPendingUntilScanned() {
        val unknown = observation(versionName = "159.0.1.1", versionCode = 159001001L)
        val missingSplit = HostAdapterResolver(ChromeBuildReader { unknown }).resolve(chromeSplitLoadable = false)
        assertEquals(ResolutionError.UNKNOWN_CHROME_BUILD, missingSplit.error)

        val loadable = HostAdapterResolver(ChromeBuildReader { unknown }).resolve(chromeSplitLoadable = true)
        assertEquals(ResolutionError.ADAPT_PENDING, loadable.error)
        assertEquals(AdapterState.UNSUPPORTED, loadable.states.menu)
        assertNull(loadable.profile)
    }

    @Test
    fun adaptedProfileForADifferentSignerFailsClosed() {
        val unknown = observation(
            versionName = "159.0.1.1", versionCode = 159001001L,
            signer = "ab".repeat(32),
        )
        val resolver = HostAdapterResolver(
            ChromeBuildReader { unknown },
            adapted = { adaptedProfile() },
        )
        val result = resolver.resolve(chromeSplitLoadable = true)
        assertEquals(ResolutionError.SIGNER_MISMATCH, result.error)
        assertNull(result.profile)
    }
}
