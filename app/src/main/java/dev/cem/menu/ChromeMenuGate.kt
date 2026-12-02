package dev.cem.menu

import android.app.Application
import android.content.pm.PackageManager
import dev.cem.host.discovery.AdapterProfile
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
        val installed = info.versionName == profile.target.versionName &&
            info.longVersionCode == profile.target.versionCode
        return if (installed && supportsTestedBuild(PACKAGE, info.versionName, info.longVersionCode, signerMatches)) {
            MenuBuildGate.INSTALLED
        } else {
            MenuBuildGate.UNSUPPORTED
        }
    }
}

/** Pure gate seam: both audited builds are accepted; any other name/code/signer stays inert. */
internal fun supportsTestedBuild(
    packageName: String,
    versionName: String?,
    versionCode: Long,
    signerMatches: Boolean,
): Boolean = packageName == ChromeMenuGate.PACKAGE && signerMatches &&
    HostAdapterCatalog.profile(versionName, versionCode) != null
