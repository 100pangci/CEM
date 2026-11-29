package dev.cem.ui

import android.content.pm.PackageManager
import android.os.Build

internal const val CHROME_PACKAGE = "com.android.chrome"

/**
 * Queries the installed Chrome package. A negative result means "not installed
 * or not visible"; it never stands in for CEM host attachment.
 */
internal fun queryChromeInstall(packageManager: PackageManager): ChromeInstallInfo = try {
    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getPackageInfo(CHROME_PACKAGE, PackageManager.PackageInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(CHROME_PACKAGE, 0)
    }
    ChromeInstallInfo(
        packageName = CHROME_PACKAGE,
        visible = true,
        versionName = info.versionName,
        versionCode = info.longVersionCode,
    )
} catch (_: PackageManager.NameNotFoundException) {
    ChromeInstallInfo(CHROME_PACKAGE, visible = false, versionName = null, versionCode = null)
} catch (_: RuntimeException) {
    ChromeInstallInfo(CHROME_PACKAGE, visible = false, versionName = null, versionCode = null)
}
