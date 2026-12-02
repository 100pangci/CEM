package dev.cem.host.discovery

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import java.security.MessageDigest

/**
 * Reads only PackageManager facts for the exact Chrome package. No class from the browser is
 * initialized here, and no package metadata is accepted from the Runtime IPC boundary.
 */
internal class InstalledChromeReader(private val app: Application) : ChromeBuildReader {
    override fun read(): ChromeBuildObservation? {
        if (app.packageName != HostAdapterCatalog.PACKAGE) return null
        val pm = app.packageManager
        val info = try {
            pm.getPackageInfo(HostAdapterCatalog.PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }
        val signer = try {
            info.signingInfo?.apkContentsSigners
                ?.singleOrNull()
                ?.let { signature ->
                    MessageDigest.getInstance("SHA-256")
                        .digest(signature.toByteArray())
                        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                }
        } catch (_: Exception) {
            null
        }
        return ChromeBuildObservation(
            packageName = info.packageName,
            versionName = info.versionName.orEmpty(),
            versionCode = info.longVersionCode,
            signerSha256 = signer,
            abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            is64Bit = Process.is64Bit(),
            splitNames = info.applicationInfo?.splitNames?.toList().orEmpty(),
            chromeSplitLoadable = false,
        )
    }
}
