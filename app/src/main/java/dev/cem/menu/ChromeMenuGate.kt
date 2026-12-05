package dev.cem.menu

import android.app.Application
import android.content.pm.PackageManager
import dev.cem.host.discovery.AdapterProfile
import dev.cem.host.discovery.BuildEvidence
import dev.cem.host.discovery.ChromeBuildTarget
import dev.cem.host.discovery.HostAdapterCatalog

internal enum class MenuBuildGate {
    INSTALLED,
    NOT_INSTALLED,
    UNSUPPORTED,
}

/**
 * The exact signed Play builds for which menu anchors were audited. This gate only decides whether
 * the menu adapter may touch the host; runtime execution and the host adapter remain governed by
 * separate capability and resolver checks.
 */
internal object ChromeMenuGate {
    const val PACKAGE = HostAdapterCatalog.PACKAGE

    fun check(app: Application, profile: AdapterProfile): MenuBuildGate {
        if (app.packageName != PACKAGE) return MenuBuildGate.NOT_INSTALLED
        val pm = app.packageManager
        val info = try {
            pm.getPackageInfo(PACKAGE, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return MenuBuildGate.NOT_INSTALLED
        }
        val signerMatches = try {
            pm.hasSigningCertificate(
                PACKAGE,
                HostAdapterCatalog.SIGNER_SHA256.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
                PackageManager.CERT_INPUT_SHA256,
            )
        } catch (_: Exception) {
            false
        }
        val accepted = when (profile.evidence) {
            // A structurally adapted profile is bound to the exact installed build it was proved
            // against. The gate still re-proves the package identity and the Play signer; only the
            // "must be an audited catalog entry" requirement is dropped, because the anchors came
            // from this build's own DEX rather than a name table.
            BuildEvidence.ADAPTED -> supportsAdaptedBuild(
                PACKAGE, info.versionName, info.longVersionCode, signerMatches, profile.target,
            )
            BuildEvidence.VERIFIED, BuildEvidence.AUDITED -> supportsTestedBuild(
                PACKAGE, info.versionName, info.longVersionCode, signerMatches,
            )
        }
        return if (accepted) MenuBuildGate.INSTALLED else MenuBuildGate.UNSUPPORTED
    }
}

/**
 * Pure seam for adapted builds: the installed package must be the exact target the profile was
 * resolved for, signed by the same Play key. A profile for another build or signer is refused.
 */
internal fun supportsAdaptedBuild(
    packageName: String,
    versionName: String?,
    versionCode: Long,
    signerMatches: Boolean,
    target: ChromeBuildTarget,
): Boolean = packageName == ChromeMenuGate.PACKAGE && signerMatches &&
    versionName == target.versionName && versionCode == target.versionCode

/** Pure gate seam: both audited builds are accepted; any other name/code/signer stays inert. */
internal fun supportsTestedBuild(
    packageName: String,
    versionName: String?,
    versionCode: Long,
    signerMatches: Boolean,
): Boolean = packageName == ChromeMenuGate.PACKAGE && signerMatches &&
    HostAdapterCatalog.profile(versionName, versionCode) != null
