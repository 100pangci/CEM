package dev.cem.runtime.install.crx

import dev.cem.contract.ExtensionInstallation
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import dev.cem.runtime.install.InstallSource
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.manifest.InstallableManifest
import java.io.InputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Declared-authority changes between the installed revision and a verified
 * store update.
 *
 * [newPermissions], [newOptionalPermissions] and the host-scope lists include
 * every validated declaration, even ones the current runtime cannot execute.
 * They therefore describe what the update asks for, not what CEM grants. Only
 * [requested] (the executable manifest permissions) can be granted; the update
 * never widens persistent or implicit authority by itself.
 */
internal data class StorePermissionDiff(
    /** Executable permissions declared by the new manifest. */
    val requested: Set<String>,
    /** Executable permissions declared by the installed manifest. */
    val previousRequested: Set<String>,
    /** Declared API permissions the update adds, including unsupported names. */
    val newPermissions: Set<String>,
    /** Declared API permissions the update no longer asks for. */
    val droppedPermissions: Set<String>,
    /** Optional API permissions the update adds. */
    val newOptionalPermissions: Set<String>,
    /** Optional API permissions the update no longer asks for. */
    val droppedOptionalPermissions: Set<String>,
    /** Host permission patterns the update adds. */
    val newHostPermissions: Set<String>,
    /** Host permission patterns the update no longer asks for. */
    val droppedHostPermissions: Set<String>,
    /** Optional host permission patterns the update adds. */
    val newOptionalHostPermissions: Set<String>,
    /** Optional host permission patterns the update no longer asks for. */
    val droppedOptionalHostPermissions: Set<String>,
    /** Content-script match/exclude patterns the update adds. */
    val newScriptHosts: Set<String>,
    /** Content-script match/exclude patterns the update no longer asks for. */
    val droppedScriptHosts: Set<String>,
    /** Existing executable grants the update still declares; kept automatically. */
    val retainedGrants: Set<String>,
    /** Existing executable grants the update no longer declares and cannot keep. */
    val revokedGrants: Set<String>,
) {
    /**
     * True when the update declares any new API, optional or host-scope
     * authority. Such an update must wait for explicit review even when the
     * new declarations are not executable by the current runtime.
     */
    val declaresNewAuthority: Boolean
        get() = newDeclarations.isNotEmpty()

    /**
     * Stable labels for every newly declared authority, including declarations
     * the current runtime cannot execute. Intended for the update consent UI.
     */
    val newDeclarations: Set<String>
        get() = buildSet {
            newPermissions.forEach { add("permission:$it") }
            newOptionalPermissions.forEach { add("optional_permission:$it") }
            newHostPermissions.forEach { add("host_permission:$it") }
            newOptionalHostPermissions.forEach { add("optional_host_permission:$it") }
            newScriptHosts.forEach { add("content_script_host:$it") }
        }.toSortedSet()
}

/**
 * Official Chrome Web Store update path for an already installed revision.
 *
 * This class owns no registry or runtime state. [check] performs the public
 * update2 request, downloads only when the store offers a newer version,
 * applies the existing CRX3 verifier through
 * [InstallationStore.prepareCrx], and then reuses the installer's monotonic
 * identity/version checks. Nothing is committed and no extension code is
 * executed during a check.
 *
 * [commit] revalidates that the preview still targets the same installation
 * identity and generation, re-applies the release checks, and hands the exact
 * previewed snapshot to the platform-owned [install] callback. The callback
 * must be the platform's atomic install entry point (the management
 * repository's runtime install), so runtime leases are replaced and the
 * extension's storage partition is preserved. This class never uninstalls an
 * extension or touches its storage.
 *
 * Blocking I/O: callers must run [check] and [commit] on a background
 * dispatcher, serialized with other management writes.
 */
internal class StoreUpdateService(
    private val store: InstallationStore,
    private val install: (InstallationStore.Prepared, Set<String>, String) -> InstalledExtension,
    private val chromeVersion: () -> String? = { null },
    private val openPackage:
        (extensionId: String, installedVersion: String?, chromeVersion: String?) -> InputStream =
        { id, installedVersion, chrome ->
            ChromeWebStore.openPackage(id, installedVersion, chrome)
        },
    private val prepare: (InputStream, String) -> InstallationStore.Prepared =
        { input, id -> store.prepareCrx(input, expectedStoreId = id) },
) {
    /**
     * Checks the public store for a newer release of an installed store
     * extension and returns a verified, disk-backed preview.
     *
     * Returns null when the store offers nothing newer. The caller must call
     * either [Update.discard] or [commit]. A non-store installation is never
     * sent to the store and fails closed.
     */
    fun check(installed: InstalledExtension): Update? {
        if (installed.source != InstallSource.CHROME_WEB_STORE) {
            throw InstallException(
                InstallFailure.RELEASE_IDENTITY_MISMATCH,
                "only official store installations can be updated from the store",
            )
        }
        val download = try {
            openPackage(installed.id, installed.manifest.version.text, chromeVersion())
        } catch (error: InstallException) {
            if (error.failure == InstallFailure.STORE_NO_UPDATE) return null
            throw error
        }
        val prepared = download.use { prepare(it, installed.id) }
        try {
            if (prepared.source != InstallSource.CHROME_WEB_STORE ||
                prepared.extensionId != installed.id
            ) {
                throw InstallException(
                    InstallFailure.RELEASE_IDENTITY_MISMATCH,
                    "update package identity differs from the installed extension",
                )
            }
            // Source, full developer-key fingerprint, extension id and a
            // strictly greater numeric version are checked against persistent
            // state, not against the network offer alone.
            store.checkPreparedUpdate(prepared, installed)
            val requested = prepared.manifest.permissions
            val previousRequested = installed.manifest.permissions
            val current = installed.compatibility
            val next = prepared.compatibility
            val previousPermissions = current?.permissions?.toSet() ?: previousRequested
            val previousOptional = current?.optionalPermissions?.toSet().orEmpty()
            val previousHosts = current?.hostPermissions?.toSet().orEmpty()
            val previousOptionalHosts = current?.optionalHostPermissions?.toSet().orEmpty()
            val previousScriptHosts = current?.contentScriptHostScope()
                ?: installed.manifest.contentScripts
                    .flatMap { it.matches + it.excludeMatches }
                    .map { it.source }
                    .toSet()
            val nextScriptHosts = next.contentScriptHostScope()
            val permissions = StorePermissionDiff(
                requested = requested.toSortedSet(),
                previousRequested = previousRequested.toSortedSet(),
                newPermissions = (next.permissions.toSet() - previousPermissions).toSortedSet(),
                droppedPermissions = (previousPermissions - next.permissions.toSet()).toSortedSet(),
                newOptionalPermissions = (next.optionalPermissions.toSet() - previousOptional).toSortedSet(),
                droppedOptionalPermissions = (previousOptional - next.optionalPermissions.toSet()).toSortedSet(),
                newHostPermissions = (next.hostPermissions.toSet() - previousHosts).toSortedSet(),
                droppedHostPermissions = (previousHosts - next.hostPermissions.toSet()).toSortedSet(),
                newOptionalHostPermissions =
                    (next.optionalHostPermissions.toSet() - previousOptionalHosts).toSortedSet(),
                droppedOptionalHostPermissions =
                    (previousOptionalHosts - next.optionalHostPermissions.toSet()).toSortedSet(),
                newScriptHosts = (nextScriptHosts - previousScriptHosts).toSortedSet(),
                droppedScriptHosts = (previousScriptHosts - nextScriptHosts).toSortedSet(),
                retainedGrants = (installed.grantedPermissions intersect requested).toSortedSet(),
                revokedGrants = (installed.grantedPermissions - requested).toSortedSet(),
            )
            return Update(
                extensionId = installed.id,
                fromVersion = installed.manifest.version.text,
                toVersion = prepared.manifest.version.text,
                prepared = prepared,
                permissions = permissions,
                expectedIdentity = installed.identity,
                expectedGeneration = installed.generation,
            )
        } catch (error: Throwable) {
            prepared.discard()
            throw error
        }
    }

    /**
     * Atomically installs the previewed revision through the platform callback.
     *
     * Existing grants that the update still declares are preserved. A
     * permission that the update newly declares is granted only when it is
     * named explicitly in [approvedNewPermissions]; the default therefore
     * installs an update without silently gaining authority.
     */
    fun commit(
        update: Update,
        approvedNewPermissions: Set<String> = emptySet(),
    ): InstalledExtension {
        try {
            val current = store.get(update.extensionId)
            if (current.identity != update.expectedIdentity ||
                current.generation != update.expectedGeneration
            ) {
                throw InstallException(
                    InstallFailure.UPDATE_TARGET_CHANGED,
                    "installation changed since the update check",
                )
            }
            // Re-check against the current revision so a preview cannot cross a
            // source, developer-identity or version change.
            store.checkPreparedUpdate(update.prepared, current)
            if (!update.prepared.manifest.permissions.containsAll(approvedNewPermissions)) {
                throw InstallException(
                    InstallFailure.UNGRANTED_PERMISSION,
                    "approved permission is not declared by the update",
                )
            }
            val grants = update.permissions.retainedGrants + approvedNewPermissions
            return install(update.prepared, grants, update.extensionId)
        } catch (error: Throwable) {
            update.prepared.discard()
            throw error
        }
    }

    /**
     * One verified update preview. It owns a staged snapshot and must be
     * committed or discarded; it never becomes visible to the runtime until
     * [commit] succeeds.
     */
    internal class Update internal constructor(
        val extensionId: String,
        val fromVersion: String,
        val toVersion: String,
        /** The exact verified package preview used for consent and diagnostics. */
        val prepared: InstallationStore.Prepared,
        val permissions: StorePermissionDiff,
        internal val expectedIdentity: ExtensionInstallation,
        internal val expectedGeneration: Long,
    ) {
        /** Grants that may be carried over without a new approval. */
        val automaticGrants: Set<String> get() = permissions.retainedGrants

        /** True when the update declares any new authority that must be reviewed. */
        val requiresPermissionApproval: Boolean get() = permissions.declaresNewAuthority

        /** Releases the staged snapshot when the update will not be committed. */
        fun discard() = prepared.discard()
    }
}

/**
 * Content-script match/exclude patterns count as host allow scope for update
 * review even when the declaration itself is withheld from execution.
 */
private fun InstallableManifest?.contentScriptHostScope(): Set<String> {
    val manifest = this ?: return emptySet()
    val result = linkedSetOf<String>()
    for (script in manifest.declaredContentScripts) {
        val executable = script.executable ?: continue
        result.addAll(executable.matches.map { it.source })
        result.addAll(executable.excludeMatches.map { it.source })
    }
    val rawScripts = manifest.rawManifest["content_scripts"] as? JsonArray ?: return result
    for (item in rawScripts) {
        val script = item as? JsonObject ?: continue
        for (name in CONTENT_SCRIPT_HOST_FIELDS) {
            val values = script[name] as? JsonArray ?: continue
            for (value in values) {
                val pattern = (value as? JsonPrimitive)
                    ?.takeIf { primitive -> primitive.isString }
                    ?.content
                    ?: continue
                result += pattern
            }
        }
    }
    return result
}

private val CONTENT_SCRIPT_HOST_FIELDS = arrayOf("matches", "exclude_matches")
