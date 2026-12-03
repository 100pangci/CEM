package dev.cem.host.discovery

import dev.cem.contract.HostBuildIdentity

/**
 * Exact signed Chrome build a host adapter profile was audited against. The version code selects
 * the split APK set; the signer prevents applying audited R8 anchors to a repackaged build.
 */
internal data class ChromeBuildTarget(
    val versionName: String,
    val versionCode: Long,
    val signerSha256: String,
) {
    init {
        require(versionName.isNotBlank() && versionName.length <= 64)
        require(versionCode >= 0L)
        require(signerSha256.matches(Regex("[0-9a-f]{64}")))
    }
}

/**
 * Immutable facts read from the installed package. It never holds Chrome host objects and is the
 * only input to adapter resolution; no URL, title, process pointer, or self-reported host value can
 * influence the result.
 */
internal data class ChromeBuildObservation(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val signerSha256: String?,
    val abi: String,
    val sdkInt: Int,
    val is64Bit: Boolean,
    val splitNames: List<String>,
    val dexFingerprintSha256: String?,
    val chromeSplitLoadable: Boolean,
) {
    val target: ChromeBuildTarget? = signerSha256
        ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        ?.let { ChromeBuildTarget(versionName, versionCode, it) }

    val identity: HostBuildIdentity? = target?.let {
        HostBuildIdentity(
            packageName = packageName,
            versionName = it.versionName,
            versionCode = it.versionCode,
            signerSha256 = it.signerSha256,
            abi = abi,
        )
    }

    fun fingerprint(): ChromeBuildFingerprint = ChromeBuildFingerprint(
        packageName = packageName,
        versionName = versionName,
        versionCode = versionCode,
        signerSha256 = signerSha256,
        abi = abi,
        sdkInt = sdkInt,
        is64Bit = is64Bit,
        splits = splitNames.distinct().sorted(),
        dexFingerprintSha256 = dexFingerprintSha256,
        chromeSplitLoadable = chromeSplitLoadable,
    )
}

/** Cache key. Loader availability is part of the key because it changes what can be armed. */
internal data class ChromeBuildFingerprint(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val signerSha256: String?,
    val abi: String,
    val sdkInt: Int,
    val is64Bit: Boolean,
    val splits: List<String>,
    val dexFingerprintSha256: String?,
    val chromeSplitLoadable: Boolean,
)

/** Reads package facts only. A null result means the package is not installed. */
internal fun interface ChromeBuildReader {
    fun read(): ChromeBuildObservation?
}
