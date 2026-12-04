package dev.cem.runtime.pages

import dev.cem.contract.CapabilityStatus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** The only extension pages CEM can host. Arbitrary extension URLs are not page entry points. */
internal enum class ExtensionPageKind(val wireName: String) {
    POPUP("popup"),
    OPTIONS("options"),
}

/**
 * Presentation is metadata for the UI. It never changes the resource or security
 * boundary: both variants use the same isolated host.
 */
internal enum class ExtensionPagePresentation {
    DIALOG,
    TAB,
}

/** Stable machine-readable reasons. UI and diagnostics must not parse detail text. */
internal enum class ExtensionPageFailureReason(val wireName: String) {
    INVALID_REQUEST("INVALID_REQUEST"),
    HOST_NOT_CONFIGURED("HOST_NOT_CONFIGURED"),
    NOT_INSTALLED("NOT_INSTALLED"),
    DISABLED("DISABLED"),
    INCOGNITO_UNSUPPORTED("INCOGNITO_UNSUPPORTED"),
    PAGE_NOT_DECLARED("PAGE_NOT_DECLARED"),
    INVALID_DECLARATION("INVALID_DECLARATION"),
    RESOURCE_MISSING("RESOURCE_MISSING"),
    RESOURCE_TOO_LARGE("RESOURCE_TOO_LARGE"),
    RESOURCE_UNAVAILABLE("RESOURCE_UNAVAILABLE"),
    INSTALLATION_CHANGED("INSTALLATION_CHANGED"),
    INVALID_TOKEN("INVALID_TOKEN"),
    SESSION_EXPIRED("SESSION_EXPIRED"),
    SESSION_LIMIT("SESSION_LIMIT"),
    INVALID_SESSION("INVALID_SESSION"),
    PAGE_HOST_DISABLED("PAGE_HOST_DISABLED"),
    NAVIGATION_BLOCKED("NAVIGATION_BLOCKED"),
    PROCESS_ISOLATION_FAILED("PROCESS_ISOLATION_FAILED"),
    WEBVIEW_UNAVAILABLE("WEBVIEW_UNAVAILABLE"),
}

internal data class ExtensionPageDeclaration(
    val kind: ExtensionPageKind,
    val path: String,
    val openInTab: Boolean,
    /** Manifest field that declared the page, e.g. `$.action.default_popup`. */
    val sourceField: String,
) {
    val presentation: ExtensionPagePresentation
        get() = if (openInTab) ExtensionPagePresentation.TAB else ExtensionPagePresentation.DIALOG
}

internal sealed interface ExtensionPageDeclarationResult {
    data class Declared(val declaration: ExtensionPageDeclaration) : ExtensionPageDeclarationResult
    data object NotDeclared : ExtensionPageDeclarationResult
    data class Rejected(val detail: String) : ExtensionPageDeclarationResult
}

/**
 * Strict extractor for `action.default_popup`, `options_ui.page` and the legacy
 * `options_page`.
 *
 * Manifest JSON is validated at install time for syntax, but it is untrusted
 * input here as well. Only a concrete relative HTML path is accepted. A
 * malformed declaration is rejected rather than falling back to another field,
 * so UI never offers a page whose declared semantics CEM could not honour.
 */
internal object ExtensionPageManifest {
    private const val MAX_PAGE_PATH_CHARS = 1_024
    private const val MAX_PAGE_PATH_COMPONENTS = 64
    private val PAGE_SUFFIXES = listOf(".html", ".htm")

    fun declaration(manifest: JsonObject, kind: ExtensionPageKind): ExtensionPageDeclarationResult =
        when (kind) {
            ExtensionPageKind.POPUP -> popup(manifest)
            ExtensionPageKind.OPTIONS -> options(manifest)
        }

    private fun popup(manifest: JsonObject): ExtensionPageDeclarationResult {
        val action = manifest["action"] ?: return ExtensionPageDeclarationResult.NotDeclared
        if (action !is JsonObject) {
            return ExtensionPageDeclarationResult.Rejected("action must be an object")
        }
        val element = action["default_popup"] ?: return ExtensionPageDeclarationResult.NotDeclared
        if (element !is JsonPrimitive || element is kotlinx.serialization.json.JsonNull || !element.isString) {
            return ExtensionPageDeclarationResult.Rejected("action.default_popup must be a string")
        }
        // Chromium treats an empty default_popup as "no popup".
        if (element.content.isEmpty()) return ExtensionPageDeclarationResult.NotDeclared
        val path = validatePagePath(element.content)
            ?: return ExtensionPageDeclarationResult.Rejected(
                "action.default_popup is not a safe relative HTML resource path",
            )
        return ExtensionPageDeclarationResult.Declared(
            ExtensionPageDeclaration(
                kind = ExtensionPageKind.POPUP,
                path = path,
                openInTab = false,
                sourceField = "$.action.default_popup",
            ),
        )
    }

    private fun options(manifest: JsonObject): ExtensionPageDeclarationResult {
        val optionsUi = manifest["options_ui"]
        if (optionsUi != null) {
            if (optionsUi !is JsonObject) {
                return ExtensionPageDeclarationResult.Rejected("options_ui must be an object")
            }
            val page = optionsUi["page"]
            if (page != null) {
                if (page !is JsonPrimitive || page is kotlinx.serialization.json.JsonNull || !page.isString) {
                    return ExtensionPageDeclarationResult.Rejected("options_ui.page must be a string")
                }
                val path = validatePagePath(page.content)
                    ?: return ExtensionPageDeclarationResult.Rejected(
                        "options_ui.page is not a safe relative HTML resource path",
                    )
                val openInTab = when (val value = optionsUi["open_in_tab"]) {
                    null -> false
                    is JsonPrimitive -> {
                        if (value is kotlinx.serialization.json.JsonNull || value.isString) {
                            return ExtensionPageDeclarationResult.Rejected("options_ui.open_in_tab must be a boolean")
                        }
                        value.booleanOrNull
                            ?: return ExtensionPageDeclarationResult.Rejected("options_ui.open_in_tab must be a boolean")
                    }
                    else -> return ExtensionPageDeclarationResult.Rejected("options_ui.open_in_tab must be a boolean")
                }
                return ExtensionPageDeclarationResult.Declared(
                    ExtensionPageDeclaration(
                        kind = ExtensionPageKind.OPTIONS,
                        path = path,
                        openInTab = openInTab,
                        sourceField = "$.options_ui.page",
                    ),
                )
            }
            // options_ui without a page is invalid as a page declaration, but a
            // legacy options_page is still an exact, concrete declaration.
        }

        val legacy = manifest["options_page"] ?: return ExtensionPageDeclarationResult.NotDeclared
        if (legacy !is JsonPrimitive || legacy is kotlinx.serialization.json.JsonNull || !legacy.isString) {
            return ExtensionPageDeclarationResult.Rejected("options_page must be a string")
        }
        val path = validatePagePath(legacy.content)
            ?: return ExtensionPageDeclarationResult.Rejected(
                "options_page is not a safe relative HTML resource path",
            )
        return ExtensionPageDeclarationResult.Declared(
            ExtensionPageDeclaration(
                kind = ExtensionPageKind.OPTIONS,
                path = path,
                openInTab = true,
                sourceField = "$.options_page",
            ),
        )
    }

    /** Returns the canonical path, or null if the declaration must not be hosted. */
    private fun validatePagePath(raw: String): String? {
        if (raw.isEmpty() || raw.length > MAX_PAGE_PATH_CHARS) return null
        if (raw.any { it.isISOControl() || it.isWhitespace() }) return null
        if (raw.startsWith('/') || raw.startsWith('\\') || raw.contains('\\')) return null
        // No encoded aliases, scheme/query/fragment delimiters or drive letters.
        if (raw.any { it in ":?#%" }) return null
        val segments = raw.split('/')
        if (segments.size > MAX_PAGE_PATH_COMPONENTS) return null
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        val lower = raw.lowercase()
        if (PAGE_SUFFIXES.none { lower.endsWith(it) }) return null
        val normalized = try {
            dev.cem.runtime.install.InstallPaths.normalizeFilePath(raw, PAGE_LIMITS)
        } catch (_: dev.cem.runtime.install.InstallException) {
            return null
        }
        return normalized.takeIf { it == raw }
    }

    private val PAGE_LIMITS = dev.cem.runtime.install.InstallLimits()
}

/**
 * Explicit capability record for the page host. Statuses describe this slice only;
 * they do not borrow credibility from the browser-host capability registry.
 */
internal data class ExtensionPageCapability(
    val id: String,
    val status: CapabilityStatus,
    val reason: String,
)

internal class ExtensionPageCapabilities internal constructor(items: List<ExtensionPageCapability>) {
    val items: List<ExtensionPageCapability> = java.util.Collections.unmodifiableList(items.toList())

    fun status(id: String): CapabilityStatus =
        items.firstOrNull { it.id == id }?.status ?: CapabilityStatus.NOT_IMPLEMENTED

    fun isAvailable(id: String): Boolean = status(id) in AVAILABLE

    /** Every capability the UI must present as unavailable, with its reason. */
    fun unavailable(): List<ExtensionPageCapability> = items.filterNot { isAvailable(it.id) }

    companion object {
        const val POPUP = "page.popup"
        const val OPTIONS = "page.options"
        const val EXTENSION_ORIGIN = "page.extension-origin"
        const val MANIFEST_CSP = "page.manifest-csp"
        const val JAVASCRIPT = "page.javascript"
        const val PRIVILEGED_API = "page.privileged-api"
        const val PERMISSION_GRANT = "page.permission-grant"
        const val TRUSTED_EXECUTION_LEASE = "page.trusted-execution-lease"
        const val PERSISTENT_STORAGE = "page.persistent-storage"
        const val NETWORK = "page.network"
        const val REDIRECTS = "page.redirects"
        const val WORKER = "page.worker"
        const val EXTERNAL_NAVIGATION = "page.external-navigation"
        const val WINDOW_OPEN = "page.window-open"
        const val FILE_ACCESS = "page.file-access"
        const val PROCESS_ISOLATION = "page.process-isolation"
        const val THIRD_PARTY_PAGES = "page.third-party-pages"
        const val WEBRTC = "page.webrtc"
        const val NON_URLLOADER_NETWORK = "page.non-urlloader-network"

        private val AVAILABLE = setOf(
            CapabilityStatus.IMPLEMENTED,
            CapabilityStatus.EXPERIMENTAL,
            CapabilityStatus.VERIFIED,
        )

        /**
         * Immutable snapshot for the current implementation. Hosting an
         * extension page never grants extension API permissions or a web
         * execution lease.
         */
        val current: ExtensionPageCapabilities = ExtensionPageCapabilities(
            listOf(
                ExtensionPageCapability(
                    POPUP,
                    CapabilityStatus.EXPERIMENTAL,
                    "installed popup documents open in the production static-only host; no device evidence yet",
                ),
                ExtensionPageCapability(
                    OPTIONS,
                    CapabilityStatus.EXPERIMENTAL,
                    "installed options documents open in the production static-only host; no device evidence yet",
                ),
                ExtensionPageCapability(
                    JAVASCRIPT,
                    CapabilityStatus.EXPERIMENTAL,
                    "production pages keep JavaScript disabled because this WebView host does not enforce a separate process or a complete network sandbox",
                ),
                ExtensionPageCapability(
                    EXTENSION_ORIGIN,
                    CapabilityStatus.UNSUPPORTED,
                    "synthetic private https origin; not a chrome-extension:// browser principal",
                ),
                ExtensionPageCapability(
                    MANIFEST_CSP,
                    CapabilityStatus.UNSUPPORTED,
                    "a manifest extension_pages CSP is not applied; the host policy is fixed and stricter",
                ),
                ExtensionPageCapability(
                    PRIVILEGED_API,
                    CapabilityStatus.NOT_IMPLEMENTED,
                    "no chrome.* bridge is injected into extension pages",
                ),
                ExtensionPageCapability(
                    PERMISSION_GRANT,
                    CapabilityStatus.UNSUPPORTED,
                    "opening a page never grants or expands extension permissions",
                ),
                ExtensionPageCapability(
                    TRUSTED_EXECUTION_LEASE,
                    CapabilityStatus.NOT_IMPLEMENTED,
                    "no trusted page execution lease has been wired",
                ),
                ExtensionPageCapability(
                    PERSISTENT_STORAGE,
                    CapabilityStatus.UNSUPPORTED,
                    "DOM storage, WebSQL and file access are disabled; WebView-internal cookies, cache or IndexedDB may persist in the dedicated data directory and are not a supported per-page store",
                ),
                ExtensionPageCapability(
                    NETWORK,
                    CapabilityStatus.UNSUPPORTED,
                    "network loads are blocked; only package resources are served",
                ),
                ExtensionPageCapability(
                    REDIRECTS,
                    CapabilityStatus.UNSUPPORTED,
                    "remote redirects are not followed",
                ),
                ExtensionPageCapability(
                    WORKER,
                    CapabilityStatus.UNSUPPORTED,
                    "workers and service workers are blocked",
                ),
                ExtensionPageCapability(
                    EXTERNAL_NAVIGATION,
                    CapabilityStatus.UNSUPPORTED,
                    "navigation outside the page's synthetic origin is blocked",
                ),
                ExtensionPageCapability(
                    WINDOW_OPEN,
                    CapabilityStatus.UNSUPPORTED,
                    "window.open and new WebView windows are disabled",
                ),
                ExtensionPageCapability(
                    FILE_ACCESS,
                    CapabilityStatus.UNSUPPORTED,
                    "file and content URL access and file choosers are disabled",
                ),
                ExtensionPageCapability(
                    PROCESS_ISOLATION,
                    CapabilityStatus.UNSUPPORTED,
                    "same app process with a dedicated WebView data directory; no OS process split",
                ),
                ExtensionPageCapability(
                    THIRD_PARTY_PAGES,
                    CapabilityStatus.EXPERIMENTAL,
                    "installed static documents can be opened; JavaScript-enabled page hosting remains explicitly scoped and experimental",
                ),
                ExtensionPageCapability(
                    WEBRTC,
                    CapabilityStatus.UNSUPPORTED,
                    "production pages disable JavaScript; script-enabled fixture mode does not establish WebRTC network isolation",
                ),
                ExtensionPageCapability(
                    NON_URLLOADER_NETWORK,
                    CapabilityStatus.UNSUPPORTED,
                    "production pages disable JavaScript; no non-URLLoader network path is relied upon",
                ),
            ),
        )
    }
}

internal data class ExtensionPageRequest(
    val extensionId: String,
    val kind: ExtensionPageKind,
    /** Host-assigned profile partition; the app-local page host is never incognito. */
    val profile: dev.cem.contract.ProfileKey,
)

internal data class ExtensionPageSessionInfo(
    val extensionId: String,
    val kind: ExtensionPageKind,
    val displayName: String,
    val pagePath: String,
    val startUrl: String,
    val presentation: ExtensionPagePresentation,
    /** Only explicit fixture policies may enable script execution. */
    val javaScriptEnabled: Boolean,
    val capabilities: ExtensionPageCapabilities,
)

/** Opaque, process-local page session handle. Never encode it into an Intent. */
internal class ExtensionPageHandle internal constructor() {
    override fun toString(): String = "ExtensionPageHandle(<opaque>)"
}

/**
 * Launch material for the UI. The token is a bearer secret and is deliberately
 * excluded from [toString]; redirect it only through
 * `ExtensionPageActivity.createIntent(context, launch.token)`.
 */
internal class ExtensionPageLaunch internal constructor(
    val token: String,
    val info: ExtensionPageSessionInfo,
    val expiresAtMillis: Long,
) {
    val extensionId: String get() = info.extensionId
    val kind: ExtensionPageKind get() = info.kind
    val displayName: String get() = info.displayName
    val pagePath: String get() = info.pagePath
    val startUrl: String get() = info.startUrl
    val presentation: ExtensionPagePresentation get() = info.presentation
    val capabilities: ExtensionPageCapabilities get() = info.capabilities

    override fun toString(): String =
        "ExtensionPageLaunch(extensionId=$extensionId, kind=$kind, token=<redacted>)"
}

internal sealed interface ExtensionPageOpenResult {
    data class Started(val launch: ExtensionPageLaunch) : ExtensionPageOpenResult
    data class Rejected(
        val reason: ExtensionPageFailureReason,
        val detail: String,
    ) : ExtensionPageOpenResult
}

internal sealed interface ExtensionPageClaimResult {
    data class Claimed(
        val handle: ExtensionPageHandle,
        val info: ExtensionPageSessionInfo,
    ) : ExtensionPageClaimResult

    data class Rejected(
        val reason: ExtensionPageFailureReason,
        val detail: String,
    ) : ExtensionPageClaimResult
}

internal sealed interface ExtensionPageLoadResult {
    class Loaded(
        val mime: String,
        val bytes: ByteArray,
        val headers: Map<String, String>,
    ) : ExtensionPageLoadResult

    data class Rejected(
        val reason: ExtensionPageFailureReason,
        val detail: String,
        val statusCode: Int = 403,
    ) : ExtensionPageLoadResult
}

internal data class ExtensionPageNavigationDecision(
    val allowed: Boolean,
    val reason: ExtensionPageFailureReason? = null,
)

internal data class ExtensionPageAvailability(
    val extensionId: String,
    val displayName: String,
    val popup: ExtensionPageDeclarationResult,
    val options: ExtensionPageDeclarationResult,
)

internal sealed interface ExtensionPageAvailabilityResult {
    data class Found(val availability: ExtensionPageAvailability) : ExtensionPageAvailabilityResult
    data class Rejected(
        val reason: ExtensionPageFailureReason,
        val detail: String,
    ) : ExtensionPageAvailabilityResult
}
