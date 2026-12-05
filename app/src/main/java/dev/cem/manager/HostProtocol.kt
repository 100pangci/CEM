package dev.cem.manager

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import dev.cem.probe.BuildConfig
import java.security.MessageDigest

internal fun List<ManagedExtension>.catalogDigest(): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    forEach { row ->
        digest.update(row.id.toByteArray(Charsets.US_ASCII))
        digest.update(row.revision.toByteArray(Charsets.US_ASCII))
        digest.update(0)
    }
    return digest.digest()
}

internal object HostProtocol {
    const val AUTHORITY = BuildConfig.APPLICATION_ID + ".host"
    val uri: Uri get() = Uri.parse("content://$AUTHORITY")
    const val CHROME = "com.android.chrome"
    const val SCHEMA = 1
    const val RUNTIME_SCHEMA = 2
    const val REGISTER = "register"
    const val LIST = "list"
    const val ENABLE = "enable"
    const val SET_GRANTS = "setGrants"
    const val OPEN_PAGE = "openPage"
    const val STORE_START = "storeStart"
    const val STORE_PREVIEW = "storePreview"
    const val STORE_CONFIRM = "storeConfirm"
    const val STORE_DISCARD = "storeDiscard"
    const val RUNTIME_OPEN_DOCUMENT = "runtimeOpenDocument"
    const val RUNTIME_PHASE = "runtimePhase"
    const val RUNTIME_BIND = "runtimeBind"
    const val RUNTIME_DISPATCH = "runtimeDispatch"
    const val RUNTIME_CLOSE_DOCUMENT = "runtimeCloseDocument"
    const val RUNTIME_CLOSE_SESSION = "runtimeCloseSession"
    const val RUNTIME_DRAIN = "runtimeDrain"
    const val RUNTIME_LISTEN_MESSAGES = "runtimeListenMessages"
    const val PAGE_SIZE = 8
    const val CHANGE = 1
    const val CALLBACK_DESCRIPTOR = "dev.cem.host.ChangeV1"
    const val INSTALL_ACTION = "dev.cem.action.INSTALL"
    const val MANAGE_ACTION = "dev.cem.action.MANAGE"
    const val ACTIVITY = "dev.cem.ui.MainActivity"
    // SPKI SHA-256 of the single current signer on the audited Play Stable 158 ARM64 set.
    // Unknown signing keys/rotations are not automatically accepted.
    const val CHROME_KEY = "2b06490d2d24305c6a90dbf74cc42f50183d207d572f8079e5d92fb2c2a0cda1"
}

internal data class HostRow(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val icon: Bitmap?,
    val revision: String,
    /** Manifest-declared popup/options pages, whether the current host policy allows them or not. */
    val declaredPageKinds: Set<String> = emptySet(),
    /** Page kinds currently allowed by the configured CEM page-host policy. */
    val pageKinds: Set<String> = emptySet(),
    /** API permissions this runtime can execute and the owner may grant. */
    val executablePermissions: List<String> = emptyList(),
    /** Optional permissions declared by the manifest; not grantable in this slice. */
    val optionalPermissions: List<String> = emptyList(),
    /** Declared permissions the runtime cannot execute. */
    val unavailablePermissions: List<String> = emptyList(),
    /** Executable permissions currently granted by the owner. */
    val grantedPermissions: Set<String> = emptySet(),
)

internal data class HostStorePreview(
    val extensionId: String,
    val name: String,
    val version: String,
    val manifestVersion: Int,
    val permissions: List<String>,
    val matches: List<String>,
    val excludeMatches: List<String>,
    val timings: List<String>,
    val unavailablePermissions: List<String>,
    val optionalPermissions: List<String>,
    val declaredHosts: List<String>,
    val compatibilityGaps: List<String>,
    val description: String? = null,
)

internal fun acceptsChromeCaller(uid: Int, chromeUid: Int, packages: List<String>, keys: List<String>): Boolean =
    uid >= 0 && uid == chromeUid && packages == listOf(HostProtocol.CHROME) && keys == listOf(HostProtocol.CHROME_KEY)

@Suppress("DEPRECATION")
internal fun authenticateChrome(pm: PackageManager, callerUid: Int): Boolean = try {
    val packages = pm.getPackagesForUid(callerUid)?.toList().orEmpty()
    if (packages != listOf(HostProtocol.CHROME)) false else {
        val info = pm.getPackageInfo(HostProtocol.CHROME, PackageManager.GET_SIGNING_CERTIFICATES)
        val signerKeys = info.signingInfo?.apkContentsSigners.orEmpty().map { signature ->
            val cert = java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(signature.toByteArray().inputStream())
            MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded).joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
        }
        acceptsChromeCaller(callerUid, info.applicationInfo?.uid ?: -1, packages, signerKeys)
    }
} catch (_: Exception) {
    false
}