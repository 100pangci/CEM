package dev.cem.host.discovery

import dev.cem.contract.HostBuildIdentity

internal enum class AdapterState(val wireName: String) {
    SUPPORTED("SUPPORTED"),
    UNSUPPORTED("UNSUPPORTED"),
    UNAVAILABLE("UNAVAILABLE"),
}

internal enum class ExecutionState(val wireName: String) {
    /** Native execution is never inferred from adapter support; it stays behind its own gate. */
    GATED("GATED"),
    UNAVAILABLE("UNAVAILABLE"),
}

internal enum class CacheState(val wireName: String) {
    MISS("MISS"),
    HIT("HIT"),
    BYPASS("BYPASS"),
}

internal enum class ResolutionError(val wireName: String) {
    NONE("NONE"),
    NOT_INSTALLED("NOT_INSTALLED"),
    READER_FAILED("READER_FAILED"),
    UNKNOWN_CHROME_BUILD("UNKNOWN_CHROME_BUILD"),
    SIGNER_MISMATCH("SIGNER_MISMATCH"),
    SPLIT_MISSING("SPLIT_MISSING"),
    ABI_MISMATCH("ABI_MISMATCH"),
    SDK_MISMATCH("SDK_MISMATCH"),
}

/** Independent adapter dimensions. Each value is a bounded fact, never derived from another. */
internal data class AdapterStates(
    val host: AdapterState,
    val menu: AdapterState,
    val execution: ExecutionState,
)

internal data class HostAdapterResolution(
    val build: HostBuildIdentity?,
    val profile: AdapterProfile?,
    val states: AdapterStates,
    val evidence: AdapterEvidence,
    val cache: CacheState,
    val error: ResolutionError,
) {
    val adapterId: String? get() = if (states.host == AdapterState.SUPPORTED) HostAdapterCatalog.ADAPTER_ID else null
    val hostProfile: HostAnchorProfile? get() = profile?.host
    val menuProfile: MenuAnchorProfile? get() = profile?.menu

    companion object {
        fun unavailable(
            error: ResolutionError,
            cache: CacheState,
            build: HostBuildIdentity? = null,
            profile: AdapterProfile? = null,
        ): HostAdapterResolution = HostAdapterResolution(
            build = build,
            profile = profile,
            states = AdapterStates(
                host = AdapterState.UNSUPPORTED,
                menu = AdapterState.UNSUPPORTED,
                execution = ExecutionState.UNAVAILABLE,
            ),
            evidence = AdapterEvidence.NONE,
            cache = cache,
            error = error,
        )
    }
}

internal enum class AdapterEvidence(val wireName: String) {
    VERIFIED("VERIFIED"),
    AUDITED("AUDITED"),
    NONE("NONE"),
}

/**
 * Resolves the installed Chrome build to an audited adapter profile. Three axes stay independent:
 * host adapter structure, app-menu structure, and native execution. A hit only reuses package facts;
 * it never upgrades execution permission.
 */
internal class HostAdapterResolver(
    private val reader: ChromeBuildReader,
    private val cache: HostAdapterCache = HostAdapterCache(),
) {
    private companion object {
        val SHA256_HEX = Regex("[0-9a-f]{64}")
    }

    fun resolve(chromeSplitLoadable: Boolean): HostAdapterResolution {
        val observation = try {
            reader.read()
        } catch (_: Exception) {
            return HostAdapterResolution.unavailable(ResolutionError.READER_FAILED, CacheState.BYPASS)
        } catch (_: LinkageError) {
            return HostAdapterResolution.unavailable(ResolutionError.READER_FAILED, CacheState.BYPASS)
        } ?: return HostAdapterResolution.unavailable(ResolutionError.NOT_INSTALLED, CacheState.BYPASS)

        val keyed = observation.copy(chromeSplitLoadable = chromeSplitLoadable)
        val fingerprint = keyed.fingerprint()
        if (fingerprint.dexFingerprintSha256?.matches(SHA256_HEX) != true) {
            return compute(keyed).copy(cache = CacheState.BYPASS)
        }
        val cached = cache.resolve(fingerprint) { compute(keyed) }
        val effectiveCache = if (cached.hit) CacheState.HIT else CacheState.MISS
        return cached.resolution.copy(cache = effectiveCache)
    }

    private fun compute(observation: ChromeBuildObservation): HostAdapterResolution {
        if (observation.packageName != HostAdapterCatalog.PACKAGE) {
            return HostAdapterResolution.unavailable(ResolutionError.NOT_INSTALLED, CacheState.MISS)
        }
        val profile = HostAdapterCatalog.profile(observation.versionName, observation.versionCode)
            ?: return HostAdapterResolution.unavailable(
                ResolutionError.UNKNOWN_CHROME_BUILD,
                CacheState.MISS,
                build = observation.identity,
            )
        val target = observation.target
        if (target == null || target.signerSha256 != profile.target.signerSha256) {
            return HostAdapterResolution.unavailable(
                ResolutionError.SIGNER_MISMATCH,
                CacheState.MISS,
                build = observation.identity,
            )
        }

        val menu = if (observation.chromeSplitLoadable) AdapterState.SUPPORTED else AdapterState.UNSUPPORTED
        val hostFailure = when {
            !observation.chromeSplitLoadable -> ResolutionError.SPLIT_MISSING
            observation.abi != HostAdapterCatalog.ARM64 || !observation.is64Bit -> ResolutionError.ABI_MISMATCH
            observation.sdkInt != HostAdapterCatalog.VERIFIED_SDK -> ResolutionError.SDK_MISMATCH
            else -> ResolutionError.NONE
        }
        val host = if (hostFailure == ResolutionError.NONE) AdapterState.SUPPORTED else AdapterState.UNSUPPORTED
        return HostAdapterResolution(
            build = observation.identity,
            profile = profile,
            states = AdapterStates(
                host = host,
                menu = menu,
                execution = ExecutionState.GATED,
            ),
            evidence = when (profile.evidence) {
                BuildEvidence.VERIFIED -> AdapterEvidence.VERIFIED
                BuildEvidence.AUDITED -> AdapterEvidence.AUDITED
            },
            cache = CacheState.MISS,
            error = hostFailure,
        )
    }
}
