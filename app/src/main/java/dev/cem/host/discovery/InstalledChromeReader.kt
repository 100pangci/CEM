package dev.cem.host.discovery

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import java.io.File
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
        val appInfo = info.applicationInfo
        val splitNames = appInfo?.splitNames?.toList().orEmpty()
        val splitSourceDirs = appInfo?.splitSourceDirs?.toList().orEmpty()
        val dexFingerprint = try {
            val baseSource = appInfo?.sourceDir?.takeIf { it.isNotBlank() }
            if (baseSource == null || splitNames.size != splitSourceDirs.size) {
                null
            } else {
                ChromeDexFingerprinter().fingerprint(
                    baseApk = File(baseSource),
                    splitApks = splitNames.zip(splitSourceDirs).map { (name, path) -> name to File(path) },
                )
            }
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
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
            splitNames = splitNames,
            dexFingerprintSha256 = dexFingerprint,
            chromeSplitLoadable = false,
        )
    }
}
