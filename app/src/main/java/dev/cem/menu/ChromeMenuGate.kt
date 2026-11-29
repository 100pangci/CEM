package dev.cem.menu

import android.app.Application
import android.content.pm.PackageManager

internal enum class MenuBuildGate {
    INSTALLED,
    NOT_INSTALLED,
    UNSUPPORTED,
}

/**
 * The exact Play Stable build for which the menu anchors were audited. This gate only decides
 * whether the menu adapter may touch the host; runtime capabilities remain governed by the
 * separate host adapter.
 */
internal object ChromeMenuGate {
    const val PACKAGE = "com.android.chrome"
    const val VERSION = "158.0.8127.42"
    const val VERSION_CODE = 812704204L
    const val SIGNER_SHA256 = "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83"

    fun check(app: Application): MenuBuildGate {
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
                SIGNER_SHA256.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
                PackageManager.CERT_INPUT_SHA256,
            )
        } catch (_: Exception) {
            false
        }
        return if (supportsTestedBuild(PACKAGE, info.versionName, info.longVersionCode, signerMatches)) {
            MenuBuildGate.INSTALLED
        } else {
            MenuBuildGate.UNSUPPORTED
        }
    }
}

internal fun supportsTestedBuild(
    packageName: String,
    versionName: String?,
    versionCode: Long,
    signerMatches: Boolean,
): Boolean = packageName == ChromeMenuGate.PACKAGE && signerMatches &&
    versionName == ChromeMenuGate.VERSION && versionCode == ChromeMenuGate.VERSION_CODE
