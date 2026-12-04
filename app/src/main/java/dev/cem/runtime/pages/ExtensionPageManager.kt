package dev.cem.runtime.pages

import dev.cem.contract.InstallationRef
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallPaths
import dev.cem.runtime.install.InstalledExtension
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.JsonObject

/** Immutable, bounded view of one installed revision for the page host. */
internal class ExtensionPageInstallation internal constructor(
    val reference: InstallationRef,
    val enabled: Boolean,
    val manifestJson: JsonObject,
    val displayName: String,
    private val sizeProvider: (String) -> Long?,
    private val reader: (String, Int) -> ByteArray?,
) {
    fun sizeOf(path: String): Long? = sizeProvider(path)

    fun readBounded(path: String, maxBytes: Int): ByteArray? = reader(path, maxBytes)
}

/** Authoritative, read-only catalog. It must never be a second installation registry. */
internal fun interface ExtensionPageCatalog {
    fun get(extensionId: String): ExtensionPageInstallation?
}

/**
 * Adapter over the manager-owned [InstalledExtension] snapshot.
 *
 * The lookup must return the currently authoritative revision (normally
 * `InstallationStore.get`). This class keeps only an immutable snapshot and
 * never writes installation state.
 */
internal class InstallationPageCatalog(
    private val lookup: (String) -> InstalledExtension?,
) : ExtensionPageCatalog {
    override fun get(extensionId: String): ExtensionPageInstallation? {
        val extension = lookup(extensionId) ?: return null
        return ExtensionPageInstallation(
            reference = InstallationRef(extension.identity, extension.generation),
            enabled = extension.enabled,
            manifestJson = extension.manifestJson,
            displayName = extension.manifest.name,
            sizeProvider = extension::resourceSize,
            reader = { path, maxBytes -> extension.readResource(path, maxBytes.toLong()) },
        )
    }
}

internal fun extensionPageManager(
    lookup: (String) -> InstalledExtension?,
    policy: ExtensionPageHostPolicy = ExtensionPageHostPolicy.disabled,
): ExtensionPageManager = ExtensionPageManager(InstallationPageCatalog(lookup), policy = policy)

/**
 * Explicit scope for the page host.
 *
 * Production may expose installed popup/options documents in a static-only mode.
 * Script execution remains disabled unless an explicitly named fixture or
 * experimental policy opts into it. This keeps the default production page
 * entry from gaining WebRTC or other script-driven network paths.
 */
internal class ExtensionPageHostPolicy(
    allowedExtensionIds: Set<String> = emptySet(),
    val allowAllInstalledExtensions: Boolean = false,
    /** Separate host-owned opt-in. Production policy never enables scripts. */
    scriptExecutionExtensionIds: Set<String> = emptySet(),
) {
    val allowedExtensionIds: Set<String> = java.util.Collections.unmodifiableSet(allowedExtensionIds.toSet())
    val scriptExecutionExtensionIds: Set<String> =
        java.util.Collections.unmodifiableSet(scriptExecutionExtensionIds.toSet())

    init {
        require(allowedExtensionIds.all { InstallPaths.isExtensionId(it) }) {
            "allowed page extension ids must be valid extension ids"
        }
        require(scriptExecutionExtensionIds.all { InstallPaths.isExtensionId(it) }) {
            "script-enabled page extension ids must be valid extension ids"
        }
        require(scriptExecutionExtensionIds.all { it in allowedExtensionIds }) {
            "script execution must be separately scoped to explicitly allowed extensions"
        }
    }

    val enabled: Boolean
        get() = allowAllInstalledExtensions || allowedExtensionIds.isNotEmpty()

    fun allows(extensionId: String): Boolean =
        allowAllInstalledExtensions || extensionId in allowedExtensionIds

    fun allowsScriptExecution(extensionId: String): Boolean =
        extensionId in scriptExecutionExtensionIds

    companion object {
        val disabled = ExtensionPageHostPolicy()
        /** Installed popup/options documents are exposed with scripts disabled. */
        val productionStaticPages = ExtensionPageHostPolicy(allowAllInstalledExtensions = true)

        /** Script-enabled policy for an explicit, extension-scoped rendering fixture. */
        fun fixtures(vararg extensionIds: String): ExtensionPageHostPolicy {
            val ids = extensionIds.toSet()
            return ExtensionPageHostPolicy(
                allowedExtensionIds = ids,
                scriptExecutionExtensionIds = ids,
            )
        }
    }
}

/**
 * Host/UI callback for forced page teardown. Invoked from an arbitrary thread
 * while the manager monitor is held; it must not call back into the manager
 * synchronously. The Activity posts teardown to its main thread and destroys
 * the WebView so already-loaded page JavaScript cannot keep running.
 */
internal fun interface ExtensionPageObserver {
    fun onPageRevoked(reason: ExtensionPageFailureReason)
}

internal data class ExtensionPageLimits(
    val maxDocumentBytes: Int = 2 * 1024 * 1024,
    val maxResourceBytes: Int = 4 * 1024 * 1024,
    val maxPendingLaunches: Int = 8,
    val maxActiveSessions: Int = 8,
    val claimTtlMillis: Long = 30_000L,
    val maxTokenChars: Int = 128,
) {
    init {
        require(maxDocumentBytes > 0) { "maxDocumentBytes must be positive" }
        require(maxResourceBytes >= maxDocumentBytes) { "maxResourceBytes must cover the document limit" }
        require(maxPendingLaunches > 0) { "maxPendingLaunches must be positive" }
        require(maxActiveSessions > 0) { "maxActiveSessions must be positive" }
        require(claimTtlMillis > 0L) { "claimTtlMillis must be positive" }
        require(maxTokenChars >= 32) { "maxTokenChars is too small" }
    }
}

/**
 * Host-independent page session owner.
 *
 * ## Security boundary
 * - A launch is bound to one immutable `InstallationRef` plus the declared
 *   popup/options path. The request cannot select a web document, frame,
 *   execution context or extension API permission.
 * - Every resource read re-resolves the authoritative installation and checks
 *   `InstallationRef` + generation + enablement. Disable, update, revoke and
 *   uninstall invalidate outstanding sessions.
 * - Only resources of that exact extension are served, through a synthetic
 *   private origin. Percent-encoded paths, traversal, cross-extension hosts,
 *   queries that select a different file and external URLs are rejected.
 * - Opening a page never modifies grants and never creates an `ExecutionScope`,
 *   lease or browser identity. The page has no privileged JavaScript bridge.
 *
 * ## Concurrency
 * All public methods are serialized. The catalog may perform bounded file reads
 * while the monitor is held; it must not call back into this manager.
 */
internal class ExtensionPageManager(
    private val catalog: ExtensionPageCatalog,
    private val limits: ExtensionPageLimits = ExtensionPageLimits(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val policy: ExtensionPageHostPolicy = ExtensionPageHostPolicy.disabled,
) : AutoCloseable {
    private val pending = LinkedHashMap<String, PendingLaunch>()
    private val active = LinkedHashMap<ExtensionPageHandle, ActiveSession>()
    private val random = SecureRandom()
    private var closed = false

    @Synchronized
    fun open(request: ExtensionPageRequest): ExtensionPageOpenResult {
        if (closed) return rejected(ExtensionPageFailureReason.INVALID_REQUEST, "page manager is closed")
        if (!InstallPaths.isExtensionId(request.extensionId)) {
            return rejected(ExtensionPageFailureReason.INVALID_REQUEST, "invalid extension id")
        }
        if (request.profile.incognito) {
            return rejected(
                ExtensionPageFailureReason.INCOGNITO_UNSUPPORTED,
                "extension pages are not available in an incognito profile",
            )
        }
        if (!policy.allows(request.extensionId)) {
            return rejected(
                ExtensionPageFailureReason.PAGE_HOST_DISABLED,
                "page hosting is not allowlisted for this extension",
            )
        }
        if (pending.size >= limits.maxPendingLaunches || active.size >= limits.maxActiveSessions) {
            return rejected(ExtensionPageFailureReason.SESSION_LIMIT, "too many page sessions")
        }

        val installation = when (val lookup = lookup(request.extensionId)) {
            is Lookup.Found -> lookup.page
            is Lookup.Missing -> return rejected(ExtensionPageFailureReason.NOT_INSTALLED, "extension is not installed")
            is Lookup.Failed -> return rejected(ExtensionPageFailureReason.RESOURCE_UNAVAILABLE, lookup.detail)
        }
        if (!installation.enabled) {
            return rejected(ExtensionPageFailureReason.DISABLED, "extension is disabled")
        }
        if (installation.reference.installation.extensionId != request.extensionId) {
            return rejected(
                ExtensionPageFailureReason.INSTALLATION_CHANGED,
                "catalog returned a different extension identity",
            )
        }

        val declaration = when (val result = ExtensionPageManifest.declaration(installation.manifestJson, request.kind)) {
            is ExtensionPageDeclarationResult.Declared -> result.declaration
            is ExtensionPageDeclarationResult.NotDeclared -> return rejected(
                ExtensionPageFailureReason.PAGE_NOT_DECLARED,
                "manifest does not declare a ${request.kind.wireName} page",
            )
            is ExtensionPageDeclarationResult.Rejected -> return rejected(
                ExtensionPageFailureReason.INVALID_DECLARATION,
                result.detail,
            )
        }

        val size = try {
            installation.sizeOf(declaration.path)
        } catch (exception: Exception) {
            return rejected(ExtensionPageFailureReason.RESOURCE_UNAVAILABLE, exception.describe())
        } ?: return rejected(ExtensionPageFailureReason.RESOURCE_MISSING, "declared page resource is missing")
        if (size > limits.maxDocumentBytes) {
            return rejected(
                ExtensionPageFailureReason.RESOURCE_TOO_LARGE,
                "declared page exceeds the document byte limit",
            )
        }
        val bytes = try {
            installation.readBounded(declaration.path, limits.maxDocumentBytes)
        } catch (exception: Exception) {
            return rejected(ExtensionPageFailureReason.RESOURCE_UNAVAILABLE, exception.describe())
        } ?: return rejected(ExtensionPageFailureReason.RESOURCE_MISSING, "declared page resource is unreadable")
        if (bytes.size > limits.maxDocumentBytes) {
            return rejected(
                ExtensionPageFailureReason.RESOURCE_TOO_LARGE,
                "declared page exceeds the document byte limit",
            )
        }

        val token = newToken()
        val now = clock()
        val expiresAt = if (now > Long.MAX_VALUE - limits.claimTtlMillis) {
            Long.MAX_VALUE
        } else {
            now + limits.claimTtlMillis
        }
        val info = ExtensionPageSessionInfo(
            extensionId = request.extensionId,
            kind = request.kind,
            displayName = installation.displayName,
            pagePath = declaration.path,
            startUrl = ExtensionPageUrl.startUrl(request.extensionId, declaration.path),
            presentation = declaration.presentation,
            javaScriptEnabled = policy.allowsScriptExecution(request.extensionId),
            capabilities = ExtensionPageCapabilities.current,
        )
        pending[token] = PendingLaunch(info, installation.reference, expiresAt)
        return ExtensionPageOpenResult.Started(ExtensionPageLaunch(token, info, expiresAt))
    }

    /** UI metadata only; does not create a session or grant anything. */
    @Synchronized
    fun availability(
        extensionId: String,
        profile: dev.cem.contract.ProfileKey,
    ): ExtensionPageAvailabilityResult {
        if (closed) return availabilityRejected(ExtensionPageFailureReason.INVALID_REQUEST, "page manager is closed")
        if (!InstallPaths.isExtensionId(extensionId)) {
            return availabilityRejected(ExtensionPageFailureReason.INVALID_REQUEST, "invalid extension id")
        }
        if (profile.incognito) {
            return availabilityRejected(
                ExtensionPageFailureReason.INCOGNITO_UNSUPPORTED,
                "extension pages are not available in an incognito profile",
            )
        }
        if (!policy.allows(extensionId)) {
            return availabilityRejected(
                ExtensionPageFailureReason.PAGE_HOST_DISABLED,
                "page hosting is not allowlisted for this extension",
            )
        }
        val installation = when (val lookup = lookup(extensionId)) {
            is Lookup.Found -> lookup.page
            is Lookup.Missing -> return availabilityRejected(ExtensionPageFailureReason.NOT_INSTALLED, "extension is not installed")
            is Lookup.Failed -> return availabilityRejected(ExtensionPageFailureReason.RESOURCE_UNAVAILABLE, lookup.detail)
        }
        if (!installation.enabled) {
            return availabilityRejected(ExtensionPageFailureReason.DISABLED, "extension is disabled")
        }
        return ExtensionPageAvailabilityResult.Found(
            ExtensionPageAvailability(
                extensionId = extensionId,
                displayName = installation.displayName,
                popup = ExtensionPageManifest.declaration(installation.manifestJson, ExtensionPageKind.POPUP),
                options = ExtensionPageManifest.declaration(installation.manifestJson, ExtensionPageKind.OPTIONS),
            ),
        )
    }

    /**
     * Consumes a launch token exactly once. The token is a bearer secret; it is
     * never persisted or exposed after this call.
     */
    @Synchronized
    fun claim(token: String): ExtensionPageClaimResult {
        if (closed) return claimRejected(ExtensionPageFailureReason.INVALID_REQUEST, "page manager is closed")
        if (token.isEmpty() || token.length > limits.maxTokenChars || token.any { it.isISOControl() }) {
            return claimRejected(ExtensionPageFailureReason.INVALID_TOKEN, "invalid launch token")
        }
        val launch = pending.remove(token)
            ?: return claimRejected(ExtensionPageFailureReason.INVALID_TOKEN, "unknown or already claimed launch token")
        if (clock() > launch.expiresAtMillis) {
            return claimRejected(ExtensionPageFailureReason.SESSION_EXPIRED, "launch token expired")
        }
        if (active.size >= limits.maxActiveSessions) {
            return claimRejected(ExtensionPageFailureReason.SESSION_LIMIT, "too many page sessions")
        }
        val handle = ExtensionPageHandle()
        active[handle] = ActiveSession(launch.info, launch.reference)
        return ExtensionPageClaimResult.Claimed(handle, launch.info)
    }

    /**
     * Registers the host UI for forced teardown. The callback fires whenever the
     * manager revokes the session (disable, update, uninstall, explicit revoke
     * or manager close). It is not called for a normal [close] initiated by the
     * page host itself.
     */
    @Synchronized
    fun observe(handle: ExtensionPageHandle, observer: ExtensionPageObserver): Boolean {
        val session = active[handle] ?: return false
        session.observer = observer
        return true
    }

    @Synchronized
    fun isActive(handle: ExtensionPageHandle): Boolean = active.containsKey(handle)

    /**
     * Re-resolves the authoritative installation without reading a resource.
     * Returns null when the session is still valid; otherwise revokes it.
     *
     * This is a defence-in-depth check for host resume/lifecycle events. A
     * manager owner that changes enablement, updates or uninstalls should also
     * call [revokeExtension] immediately so an already-executing page stops
     * without waiting for the next request or resume event.
     */
    @Synchronized
    fun validate(handle: ExtensionPageHandle): ExtensionPageFailureReason? {
        val session = active[handle] ?: return ExtensionPageFailureReason.INVALID_SESSION
        return when (val lookup = lookup(session.info.extensionId)) {
            is Lookup.Found -> {
                if (!lookup.page.enabled || lookup.page.reference != session.reference) {
                    revokeSession(handle, session, ExtensionPageFailureReason.INSTALLATION_CHANGED)
                    ExtensionPageFailureReason.INSTALLATION_CHANGED
                } else {
                    null
                }
            }
            is Lookup.Missing -> {
                revokeSession(handle, session, ExtensionPageFailureReason.INSTALLATION_CHANGED)
                ExtensionPageFailureReason.INSTALLATION_CHANGED
            }
            is Lookup.Failed -> ExtensionPageFailureReason.RESOURCE_UNAVAILABLE
        }
    }

    /**
     * Serves one page resource. This is called from WebView's background
     * request thread and is also the final authority for navigation: a URL that
     * is not part of this session's synthetic origin is never read.
     */
    @Synchronized
    fun load(handle: ExtensionPageHandle, url: String): ExtensionPageLoadResult {
        val session = active[handle] ?: return loadRejected(
            ExtensionPageFailureReason.INVALID_SESSION,
            "page session is not active",
            403,
        )
        val path = ExtensionPageUrl.parse(url, session.info.extensionId) ?: return loadRejected(
            ExtensionPageFailureReason.NAVIGATION_BLOCKED,
            "URL is outside the page's synthetic origin",
            403,
        )
        val installation = when (val lookup = lookup(session.info.extensionId)) {
            is Lookup.Found -> lookup.page
            is Lookup.Missing -> return revokeAndReject(
                handle,
                ExtensionPageFailureReason.INSTALLATION_CHANGED,
                "extension is no longer installed",
            )
            is Lookup.Failed -> return loadRejected(
                ExtensionPageFailureReason.RESOURCE_UNAVAILABLE,
                lookup.detail,
                503,
            )
        }
        if (!installation.enabled || installation.reference != session.reference) {
            return revokeAndReject(
                handle,
                ExtensionPageFailureReason.INSTALLATION_CHANGED,
                "extension generation or enablement changed",
            )
        }

        val size = try {
            installation.sizeOf(path)
        } catch (exception: Exception) {
            return loadRejected(ExtensionPageFailureReason.RESOURCE_UNAVAILABLE, exception.describe(), 503)
        } ?: return loadRejected(ExtensionPageFailureReason.RESOURCE_MISSING, "resource is missing", 404)
        if (size < 0L || size > limits.maxResourceBytes) {
            return loadRejected(ExtensionPageFailureReason.RESOURCE_TOO_LARGE, "resource exceeds the byte limit", 413)
        }
        val bytes = try {
            installation.readBounded(path, limits.maxResourceBytes)
        } catch (exception: Exception) {
            return loadRejected(ExtensionPageFailureReason.RESOURCE_UNAVAILABLE, exception.describe(), 503)
        } ?: return loadRejected(ExtensionPageFailureReason.RESOURCE_UNAVAILABLE, "resource is unreadable", 503)
        if (bytes.size > limits.maxResourceBytes) {
            return loadRejected(ExtensionPageFailureReason.RESOURCE_TOO_LARGE, "resource exceeds the byte limit", 413)
        }
        return ExtensionPageLoadResult.Loaded(
            mime = ExtensionPageSecurityPolicy.mimeFor(path),
            bytes = bytes,
            headers = ExtensionPageSecurityPolicy.responseHeaders(session.info.javaScriptEnabled),
        )
    }

    /**
     * Navigation policy before WebView performs a main-frame navigation.
     * Resource existence is still enforced by [load]; this method only decides
     * whether a URL belongs to the current session origin and never reads disk.
     */
    @Synchronized
    fun navigationAllowed(handle: ExtensionPageHandle, url: String): ExtensionPageNavigationDecision {
        val session = active[handle]
            ?: return ExtensionPageNavigationDecision(false, ExtensionPageFailureReason.INVALID_SESSION)
        return if (ExtensionPageUrl.parse(url, session.info.extensionId) != null) {
            ExtensionPageNavigationDecision(true)
        } else {
            ExtensionPageNavigationDecision(false, ExtensionPageFailureReason.NAVIGATION_BLOCKED)
        }
    }

    @Synchronized
    fun close(handle: ExtensionPageHandle): Boolean = active.remove(handle) != null

    /** Revokes every pending launch and active session for one extension. */
    @Synchronized
    fun revokeExtension(
        extensionId: String,
        reason: ExtensionPageFailureReason = ExtensionPageFailureReason.INSTALLATION_CHANGED,
    ): Int {
        val pendingKeys = pending.filterValues { it.info.extensionId == extensionId }.keys.toList()
        pendingKeys.forEach(pending::remove)
        val activeSessions = active.filterValues { it.info.extensionId == extensionId }
        activeSessions.keys.toList().forEach(active::remove)
        activeSessions.values.forEach { notifyRevoked(it, reason) }
        return pendingKeys.size + activeSessions.size
    }

    @Synchronized
    fun diagnostics(): ExtensionPageDiagnostics = ExtensionPageDiagnostics(
        activeSessions = active.size,
        pendingLaunches = pending.size,
        capabilities = ExtensionPageCapabilities.current,
        pageHostEnabled = policy.enabled,
    )

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        pending.clear()
        val sessions = active.values.toList()
        active.clear()
        sessions.forEach { notifyRevoked(it, ExtensionPageFailureReason.INVALID_SESSION) }
    }

    private fun lookup(extensionId: String): Lookup = try {
        catalog.get(extensionId)?.let(Lookup::Found) ?: Lookup.Missing
    } catch (exception: Exception) {
        Lookup.Failed(exception.describe())
    }

    private fun newToken(): String {
        val bytes = ByteArray(32)
        while (true) {
            random.nextBytes(bytes)
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            if (token !in pending) return token
        }
    }

    private fun revokeAndReject(
        handle: ExtensionPageHandle,
        reason: ExtensionPageFailureReason,
        detail: String,
    ): ExtensionPageLoadResult {
        val session = active.remove(handle)
        session?.let { notifyRevoked(it, reason) }
        return loadRejected(reason, detail, 403)
    }

    private fun revokeSession(
        handle: ExtensionPageHandle,
        session: ActiveSession,
        reason: ExtensionPageFailureReason,
    ) {
        if (active.remove(handle) != null) notifyRevoked(session, reason)
    }

    /**
     * Runs on the thread that revoked the session. A misbehaving observer must
     * not break manager state or other sessions.
     */
    private fun notifyRevoked(session: ActiveSession, reason: ExtensionPageFailureReason) {
        val observer = session.observer ?: return
        try {
            observer.onPageRevoked(reason)
        } catch (_: Exception) {
            // The manager state has already been revoked; the host is responsible
            // for its own teardown failures.
        }
    }

    private fun rejected(reason: ExtensionPageFailureReason, detail: String) =
        ExtensionPageOpenResult.Rejected(reason, detail)

    private fun claimRejected(reason: ExtensionPageFailureReason, detail: String) =
        ExtensionPageClaimResult.Rejected(reason, detail)

    private fun availabilityRejected(reason: ExtensionPageFailureReason, detail: String) =
        ExtensionPageAvailabilityResult.Rejected(reason, detail)

    private fun loadRejected(
        reason: ExtensionPageFailureReason,
        detail: String,
        statusCode: Int,
    ) = ExtensionPageLoadResult.Rejected(reason, detail, statusCode)

    private fun Exception.describe(): String = message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

    private sealed interface Lookup {
        data class Found(val page: ExtensionPageInstallation) : Lookup
        data object Missing : Lookup
        data class Failed(val detail: String) : Lookup
    }

    private data class PendingLaunch(
        val info: ExtensionPageSessionInfo,
        val reference: InstallationRef,
        val expiresAtMillis: Long,
    )

    private data class ActiveSession(
        val info: ExtensionPageSessionInfo,
        val reference: InstallationRef,
        var observer: ExtensionPageObserver? = null,
    )
}

internal data class ExtensionPageDiagnostics(
    val activeSessions: Int,
    val pendingLaunches: Int,
    val capabilities: ExtensionPageCapabilities,
    val pageHostEnabled: Boolean,
)

/** Process-local holder consumed by [dev.cem.runtime.pages.android.ExtensionPageActivity]. */
internal object ExtensionPageHost {
    private val lock = Any()

    @Volatile
    private var installed: ExtensionPageManager? = null

    /**
     * Installs the authoritative page manager. Replacing a different manager
     * closes the previous one, which revokes and destroys every page session it
     * owned; a page must never outlive the manager that authorized it.
     */
    fun install(manager: ExtensionPageManager) {
        val previous = synchronized(lock) {
            val old = installed
            installed = manager
            old
        }
        if (previous !== null && previous !== manager) previous.close()
    }

    fun manager(): ExtensionPageManager? = installed

    /** Fails closed: removing the host closes the manager and its page sessions. */
    fun uninstall() {
        val previous = synchronized(lock) {
            val old = installed
            installed = null
            old
        }
        previous?.close()
    }
}
