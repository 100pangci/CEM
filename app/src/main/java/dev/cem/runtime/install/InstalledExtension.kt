package dev.cem.runtime.install

import dev.cem.contract.ExtensionInstallation
import dev.cem.runtime.manifest.ExtensionManifest
import dev.cem.runtime.manifest.InstallableManifest
import kotlinx.serialization.json.JsonObject

/**
 * Immutable view of one installed extension revision.
 *
 * [identity] changes (its `installationId` rotates) whenever a new revision is
 * committed. Disabling an extension keeps the identity but increments
 * [generation], which lets the runtime revoke leases bound to an older
 * generation. [readText] and [readResource] read on demand from the file-backed
 * immutable snapshot; untrusted paths never reach the host filesystem directly.
 *
 * [compatibility] is the validated install-time view. It is null only if a
 * future/legacy state cannot be reconstructed, and it must never be treated as
 * an executable capability set. [manifest] remains the executable subset.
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
    val compatibility: InstallableManifest?,
    internal val resources: ResourceSnapshot,
    private val limits: InstallLimits,
) {
    val id: String
        get() = identity.extensionId

    fun readText(path: String): String = resources.readText(path)

    /**
     * Reads one resource only when it is at most [maxBytes]. Used for optional
     * display metadata such as icons so a huge rule set is never loaded just to
     * discard it.
     */
    internal fun readResource(path: String, maxBytes: Long): ByteArray? =
        resources.readBounded(path, maxBytes)

    internal fun resourceSize(path: String): Long? = resources.sizeOf(path)

    override fun toString(): String =
        "InstalledExtension(id=$id, generation=$generation, enabled=$enabled, files=${resources.entryCount})"
}
