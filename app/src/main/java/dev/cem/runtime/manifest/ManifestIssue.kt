package dev.cem.runtime.manifest

/** Stable, machine-readable reason for rejecting a manifest. */
enum class ManifestIssueCode {
    INVALID_JSON,
    DUPLICATE_KEY,
    LIMIT_EXCEEDED,
    MISSING_FIELD,
    WRONG_TYPE,
    UNKNOWN_FIELD,
    UNSUPPORTED_FIELD,
    UNSUPPORTED_VALUE,
    INVALID_VALUE,
    INVALID_MATCH_PATTERN,
    INVALID_RESOURCE_PATH,
}

/**
 * One validation error. [path] is a JSON-pointer-like location such as
 * `$.content_scripts[0].matches[1]`.
 */
data class ManifestIssue(
    val path: String,
    val code: ManifestIssueCode,
    val message: String,
) {
    override fun toString(): String = "$path [${code.name}]: $message"
}

/** Thrown only by the fail-fast convenience API, never by parsing itself. */
class ManifestValidationException(
    val issues: List<ManifestIssue>,
) : IllegalArgumentException(
    "Manifest rejected: " + issues.joinToString("; ") { it.toString() },
) {
    init {
        require(issues.isNotEmpty()) { "issues must not be empty" }
    }
}

sealed interface ManifestParseResult {
    data class Accepted(val manifest: ExtensionManifest) : ManifestParseResult

    data class Rejected(val issues: List<ManifestIssue>) : ManifestParseResult
}
