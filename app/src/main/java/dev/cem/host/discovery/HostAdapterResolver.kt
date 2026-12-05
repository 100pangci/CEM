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

    /** Unknown build: the adaptive engine has not produced a verified profile yet (scan pending). */
    ADAPT_PENDING("ADAPT_PENDING"),

    /** Unknown build: structural resolution could not prove every required anchor. */
    ADAPT_UNRESOLVED("ADAPT_UNRESOLVED"),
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
    /**
     * The audited adapter id only applies when the profile came from the catalog. A structurally
     * adapted build reports the bounded `ADAPTED` adapter code, never an audited name it was not
     * proved against; the exact build and per-anchor evidence travel in the diagnostics fields.
     */
    val adapterId: String? get() = when {
        states.host != AdapterState.SUPPORTED -> null
        evidence == AdapterEvidence.ADAPTED -> ADAPTER_ID_ADAPTED
        else -> HostAdapterCatalog.ADAPTER_ID
    }

    val hostProfile: HostAnchorProfile? get() = profile?.host
    val menuProfile: MenuAnchorProfile? get() = profile?.menu

    companion object {
        const val ADAPTER_ID_ADAPTED = "ADAPTED"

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

    /** Structurally adapted from this build's DEX, not an audited name table. */
    ADAPTED("ADAPTED"),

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
    /** Unknown-build profiles produced by the Adaptive Hook Engine, keyed by full fingerprint. */
    private val adapted: (ChromeBuildFingerprint) -> AdapterProfile? = { null },
    /**
     * When false, the audited catalog is ignored and every build must be proved structurally.
     * Debug-only lab switch for exercising the Adaptive Hook Engine against a real, known build.
     */
    private val useCatalog: Boolean = true,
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
        val audited = if (useCatalog) {
            HostAdapterCatalog.profile(observation.versionName, observation.versionCode)
        } else {
            null
        }
        val target = observation.target
        val profile = audited ?: adapted(observation.fingerprint())
        if (profile == null) {
            // Unknown build with no verified structural profile yet. The caller starts the
            // background scan; features stay disabled until it produces one.
            val pending = audited == null && observation.chromeSplitLoadable
            return HostAdapterResolution.unavailable(
                if (pending) ResolutionError.ADAPT_PENDING else ResolutionError.UNKNOWN_CHROME_BUILD,
                CacheState.MISS,
                build = observation.identity,
            )
        }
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
                BuildEvidence.ADAPTED -> AdapterEvidence.ADAPTED
            },
            cache = CacheState.MISS,
            error = hostFailure,
        )
    }
}
