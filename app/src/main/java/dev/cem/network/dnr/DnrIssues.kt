package dev.cem.network.dnr

/** Stable, machine-readable reason for rejecting a rule, ruleset or store mutation. */
enum class DnrIssueCode {
    INVALID_JSON,
    DUPLICATE_KEY,
    LIMIT_EXCEEDED,
    MISSING_FIELD,
    WRONG_TYPE,
    UNKNOWN_FIELD,
    UNSUPPORTED_FIELD,
    UNSUPPORTED_VALUE,
    INVALID_VALUE,
    DUPLICATE_RULE_ID,
    INVALID_URL_FILTER,
    INVALID_REGEX_FILTER,
    INVALID_DOMAIN,
    INVALID_RESOURCE_TYPE,
    INVALID_REDIRECT,
    INVALID_HEADER,
    INVALID_TAB_ID,
    TAB_ID_NOT_SESSION,
    INVALID_KEY,
    PERMISSION_DENIED,
    NOT_FOUND,
    STORE_CONFLICT,
}

/**
 * One validation error. [path] is a JSON-pointer-like location such as
 * `$[3].condition.resourceTypes[1]`.
 */
data class DnrIssue(
    val path: String,
    val code: DnrIssueCode,
    val message: String,
) {
    override fun toString(): String = "$path [${code.name}]: $message"
}

sealed interface DnrRulesetResult {
    data class Accepted(val ruleset: ValidatedRuleset) : DnrRulesetResult

    data class Rejected(val issues: List<DnrIssue>) : DnrRulesetResult
}

/** Thrown only by fail-fast convenience APIs, never by validation itself. */
class DnrValidationException(
    val issues: List<DnrIssue>,
) : IllegalArgumentException(
    "DeclarativeNetRequest input rejected: " + issues.joinToString("; ") { it.toString() },
) {
    init {
        require(issues.isNotEmpty()) { "issues must not be empty" }
    }
}

/** Result of an atomic ruleset mutation. A rejected mutation leaves the store unchanged. */
sealed interface DnrStoreResult {
    data class Applied(val key: RulesetKey, val rules: List<DnrRule>) : DnrStoreResult

    /** Result of [DnrRuleStore.replaceExtensionRules], which swaps several rulesets at once. */
    data class AppliedBatch(
        val extensionId: String,
        val rulesetCount: Int,
        val ruleCount: Int,
    ) : DnrStoreResult

    data class Rejected(val issues: List<DnrIssue>) : DnrStoreResult
}

/** Raised when matching cannot complete within the configured work budget. */
internal class DnrEvaluationException(val reason: String) : RuntimeException(reason)
