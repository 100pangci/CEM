package dev.cem.network.dnr

import dev.cem.contract.InstallationRef
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.manifest.MatchPattern

/**
 * Live authorization facts for one extension, supplied by the platform.
 *
 * Only the platform's install owner and Permission Manager may build this value. In particular,
 * [apiPermissions] must contain granted permissions, not merely manifest requests, and
 * [hostPermissions] must contain granted host patterns. A URL or a rule field can never add an
 * entry here. The runtime calls the provider again for every mutation and for every request
 * decision, so disabling the extension, rotating its generation or revoking a grant immediately
 * stops the old rules from participating.
 */
internal data class DnrExtensionAuthority(
    val installation: InstallationRef,
    val enabled: Boolean,
    val apiPermissions: Set<String>,
    val hostPermissions: List<MatchPattern> = emptyList(),
) {
    val hasPermission: Boolean
        get() = enabled &&
            ("declarativeNetRequest" in apiPermissions || "declarativeNetRequestWithHostAccess" in apiPermissions)

    /** True when rules with redirect or modifyHeaders actions may load. */
    val hasHostAccess: Boolean
        get() = "declarativeNetRequestWithHostAccess" in apiPermissions || hostPermissions.isNotEmpty()

    fun matches(installation: InstallationRef): Boolean = enabled && this.installation == installation

    fun coversHost(url: String): Boolean = hostPermissions.any { it.matches(url) }
}

/**
 * Builds the strict view used by [DnrExtensionService] from an installation revision.
 *
 * API permissions are limited to those declared by the compatibility view and actually granted
 * by the install owner. Host grants are not persisted by [InstalledExtension]; a platform that
 * has verified optional host access passes them explicitly. The result therefore grants nothing
 * unless the platform already stored the corresponding grant.
 */
internal fun InstalledExtension.dnrAuthority(
    grantedHostPermissions: List<MatchPattern> = emptyList(),
): DnrExtensionAuthority {
    val declaredApi: Set<String> = compatibility?.permissions?.toSet() ?: manifest.permissions
    return DnrExtensionAuthority(
        installation = InstallationRef(identity, generation),
        enabled = enabled,
        apiPermissions = declaredApi.filterTo(linkedSetOf()) { it in grantedPermissions },
        hostPermissions = grantedHostPermissions.toList(),
    )
}
