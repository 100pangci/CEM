package dev.cem.runtime.manifest

import kotlinx.serialization.json.JsonObject

/**
 * How CEM treats one validated manifest declaration.
 *
 * This is deliberately separate from [ManifestIssueCode]: an invalid manifest is
 * rejected, while an unsupported or unknown declaration is retained for consent
 * and diagnostics but must never be treated as an executable capability.
 */
enum class ManifestSupport {
    /** Validated and implemented by the current CEM runtime. */
    SUPPORTED,

    /** A valid MV3 declaration that CEM recognises but does not implement. */
    UNSUPPORTED,

    /** Not recognised by CEM. It is never executable, even if it is harmless metadata. */
    UNKNOWN,
}

/**
 * One declaration CEM will not execute exactly as written.
 *
 * [path] is a JSON-pointer-like location such as `$.permissions[2]` or
 * `$.content_scripts[0].match_about_blank`. [name] is a stable short label such
 * as `permission:tabs`, while [detail] is human-readable.
 */
data class ManifestFeature(
    val path: String,
    val name: String,
    val support: ManifestSupport,
    val detail: String,
)

/**
 * One content script exactly as declared by the manifest.
 *
 * [executable] is non-null only when every declared field is supported. If any
 * field is unsupported or unknown, the whole script is withheld from scheduling;
 * CEM does not partially apply a content script declaration.
 */
data class InstallContentScript(
    /** Position in the declared `content_scripts` array. */
    val index: Int,
    /** JSON path of the declaration, e.g. `$.content_scripts[0]`. */
    val path: String,
    /**
     * Non-null only when this declaration, in isolation, can be scheduled without
     * ignoring a field. Extension-level gates still apply: only
     * [InstallableManifest.runtimeManifest] is an execution surface.
     */
    val executable: ContentScript?,
    /** Reasons why [executable] is null; empty when it is non-null. */
    val unsupported: List<ManifestFeature>,
)

/**
 * Validated install-time view of an MV3 manifest.
 *
 * Installation and execution are modelled separately:
 * - the parse result being [InstallManifestParseResult.Accepted] means the
 *   manifest is structurally valid and may be installed;
 * - only [runtimeManifest] may be handed to the legacy scheduling runtime. It
 *   contains just the executable content scripts and executable permissions;
 * - [unsupported] lists every declaration CEM will not execute. Callers must not
 *   infer capability from the raw declarations alone.
 *
 * [rawManifest] is the validated JSON tree retained for consent, diagnostics and
 * snapshot storage. It is never executed directly.
 */
data class InstallableManifest(
    val manifestVersion: Int,
    val name: String,
    val version: ExtensionVersion,
    /** Declared API permissions, as written. May include unsupported/unknown names. */
    val permissions: List<String>,
    val optionalPermissions: List<String>,
    /** Declared host permission patterns, as written. */
    val hostPermissions: List<String>,
    val optionalHostPermissions: List<String>,
    /** Every declared content script, executable or not. This is a report, not an execution list. */
    val declaredContentScripts: List<InstallContentScript>,
    /** The only part that may reach the legacy runtime scheduler. */
    val runtimeManifest: ExtensionManifest,
    val key: String?,
    val icons: Map<Int, String>,
    /** Validated source tree, retained verbatim. */
    val rawManifest: JsonObject,
    /** Aggregated manifest-level and per-content-script limitations. */
    val unsupported: List<ManifestFeature>,
    /**
     * True when an unknown top-level declaration prevented CEM from deciding the
     * manifest's execution semantics. Such a manifest may be installed, but
     * [runtimeManifest] is deliberately empty: no script subset is executed.
     */
    val hasUnknownTopLevelDeclarations: Boolean,
) {
    /** Permissions the current runtime can enforce; unknown names are excluded. */
    val executablePermissions: Set<String>
        get() = if (hasUnknownTopLevelDeclarations) {
            emptySet()
        } else {
            permissions.filterTo(linkedSetOf()) { it in InstallManifestParser.EXECUTABLE_PERMISSIONS }
        }

    /** The executable content-script subset, identical to [runtimeManifest]. */
    val executableContentScripts: List<ContentScript>
        get() = runtimeManifest.contentScripts

    /** True only when every declared field and every content script is supported. */
    val isFullySupported: Boolean
        get() = unsupported.isEmpty() && declaredContentScripts.all { it.executable != null }

    /** True when at least one declaration is not recognised by CEM at all. */
    val hasUnknownDeclarations: Boolean
        get() = unsupported.any { it.support == ManifestSupport.UNKNOWN }
}

sealed interface InstallManifestParseResult {
    /** Structurally valid: installable, with an explicit executable subset. */
    data class Accepted(val manifest: InstallableManifest) : InstallManifestParseResult

    /** Invalid manifest: [issues] explains why installation must fail. */
    data class Rejected(val issues: List<ManifestIssue>) : InstallManifestParseResult
}
