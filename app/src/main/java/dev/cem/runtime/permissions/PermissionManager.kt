package dev.cem.runtime.permissions

import dev.cem.contract.DocumentKey
import dev.cem.contract.ExecutionScope
import dev.cem.contract.FrameKey
import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.contract.TransportSessionId
import dev.cem.runtime.manifest.MatchPattern
import java.net.URI

/** Authorization over the registry's grants. This class does not persist a second grant record. */
internal class PermissionManager {
    class Snapshot(
        val installation: InstallationRef,
        requestedApi: Set<String>,
        grantedApi: Set<String>,
        optionalApi: Set<String> = emptySet(),
        requestedHosts: List<MatchPattern> = emptyList(),
        grantedHosts: List<MatchPattern> = emptyList(),
        optionalHosts: List<MatchPattern> = emptyList(),
    ) {
        private val requestedApi = requestedApi + optionalApi
        private val grantedApi = grantedApi.toSet()
        private val requestedHosts = (requestedHosts + optionalHosts).toList()
        private val grantedHosts = grantedHosts.toList()

        fun permitsApi(permission: String): Boolean = permission in requestedApi && permission in grantedApi
        fun permitsSite(url: String): Boolean = requestedHosts.any { it.matches(url) } && grantedHosts.any { it.matches(url) }
    }

    /** Only host-authenticated, user-initiated activeTab grants may call this ingress. */
    private data class TabGrant(
        val session: TransportSessionId,
        val profile: ProfileKey,
        val frame: FrameKey,
        val document: DocumentKey,
        val installation: InstallationRef,
    )

    private data class Origin(val scheme: String, val host: String, val port: Int)
    private val tabGrants = hashMapOf<TabGrant, Origin>()

    fun allowsApi(scope: ExecutionScope, snapshot: Snapshot, permission: String): Boolean =
        !scope.profile.incognito && scope.installation == snapshot.installation && snapshot.permitsApi(permission)

    /** A main-document grant is intentionally not inherited by descendants or later documents. */
    @Synchronized
    fun grantActiveTab(scope: ExecutionScope, snapshot: Snapshot, committedUrl: String): Boolean {
        if (!allowsApi(scope, snapshot, "activeTab")) return false
        val origin = origin(committedUrl) ?: return false
        val key = scope.grantKey()
        if (tabGrants.size >= MAX_TRANSIENT_GRANTS && key !in tabGrants) return false
        tabGrants[key] = origin
        return true
    }

    @Synchronized
    fun allowsSite(scope: ExecutionScope, snapshot: Snapshot, url: String): Boolean {
        if (scope.profile.incognito || snapshot.installation != scope.installation) return false
        val targetOrigin = origin(url) ?: return false
        return snapshot.permitsSite(url) ||
            (snapshot.permitsApi("activeTab") && tabGrants[scope.grantKey()] == targetOrigin)
    }

    @Synchronized
    fun revokeDocument(session: TransportSessionId, profile: ProfileKey, frame: FrameKey, document: DocumentKey) {
        tabGrants.keys.removeAll { it.session == session && it.profile == profile && it.frame == frame && it.document == document }
    }

    @Synchronized
    fun revokeInstallation(installation: InstallationRef) { tabGrants.keys.removeAll { it.installation == installation } }

    @Synchronized
    fun revokeSession(session: TransportSessionId) { tabGrants.keys.removeAll { it.session == session } }

    @Synchronized
    fun clear() = tabGrants.clear()

    private fun ExecutionScope.grantKey() = TabGrant(session, profile, frame, document, installation)

    private fun origin(url: String): Origin? {
        if (url.length !in 1..8_192) return null
        val uri = try { URI(url) } catch (_: java.net.URISyntaxException) { return null }
        val scheme = uri.scheme?.lowercase() ?: return null
        val defaultPort = when (scheme) {
            "http" -> 80
            "https" -> 443
            else -> return null
        }
        val host = uri.host?.lowercase() ?: return null
        if (uri.rawUserInfo != null || uri.port !in -1..65535) return null
        return Origin(scheme, host, if (uri.port == -1) defaultPort else uri.port)
    }

    private companion object { const val MAX_TRANSIENT_GRANTS = 512 }
}
