package dev.cem.runtime.install

import dev.cem.bridge.rpc.ExtensionInstallation
import dev.cem.runtime.manifest.ExtensionManifest
import kotlinx.serialization.json.JsonObject

/**
 * Immutable view of one installed extension revision.
 *
 * [identity] changes (its `installationId` rotates) whenever a new revision is
 * committed. Disabling an extension keeps the identity but increments
 * [generation], which lets the runtime revoke leases bound to an older
 * generation. [readText] reads from the captured, in-memory sealed snapshot and
 * never touches the filesystem, so path strings in an extension cannot reach the
 * host filesystem.
 */
internal class InstalledExtension internal constructor(
    val identity: ExtensionInstallation,
    val manifest: ExtensionManifest,
    val manifestJson: JsonObject,
    val enabled: Boolean,
    val grantedPermissions: Set<String>,
    val generation: Long,
    internal val snapshotName: String,
    internal val keyFingerprint: String?,
    val source: InstallSource,
    val verifiedRelease: VerifiedRelease?,
    private val files: Map<String, ByteArray>,
    private val limits: InstallLimits,
) {
    val id: String
        get() = identity.extensionId

    fun readText(path: String): String {
        val normalized = InstallPaths.normalizeFilePath(path, limits)
        val bytes = files[normalized] ?: throw InstallException(
            InstallFailure.NOT_FOUND,
            "file is not part of this extension",
        )
        if (bytes.size.toLong() > limits.maxTextBytes) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "file exceeds the ${limits.maxTextBytes} byte text limit",
            )
        }
        return InstallSupport.decodeUtf8(bytes, InstallFailure.INVALID_TEXT, "extension file")
    }

    internal fun files(): Map<String, ByteArray> =
        java.util.Collections.unmodifiableMap(files)

    override fun toString(): String =
        "InstalledExtension(id=$id, generation=$generation, enabled=$enabled, files=${files.size})"
}
