package dev.cem.network.dnr

/** Sentinel mirroring `chrome.tabs.TAB_ID_NONE`. */
const val TAB_ID_NONE: Int = -1

/** Chrome WebExtensions resource types understood by this engine. */
enum class ResourceType(val wireName: String) {
    MAIN_FRAME("main_frame"),
    SUB_FRAME("sub_frame"),
    STYLESHEET("stylesheet"),
    SCRIPT("script"),
    IMAGE("image"),
    FONT("font"),
    OBJECT("object"),
    XMLHTTPREQUEST("xmlhttprequest"),
    PING("ping"),
    CSP_REPORT("csp_report"),
    MEDIA("media"),
    WEBSOCKET("websocket"),
    WEBBUNDLE("webbundle"),
    OTHER("other"),
    ;

    companion object {
        fun fromWireName(value: String): ResourceType? = entries.firstOrNull { it.wireName == value }
    }
}

/** Where a ruleset came from. Static rulesets are immutable package resources. */
enum class RulesetSource {
    STATIC,
    DYNAMIC,
    SESSION,
}

/**
 * Identifies one ruleset owned by one extension.
 *
 * [rulesetId] is required for [RulesetSource.STATIC] and forbidden for dynamic/session
 * rulesets, matching Chrome's single dynamic and single session ruleset per extension.
 * Rule IDs are unique within a ruleset; the engine never merges IDs across rulesets.
 */
data class RulesetKey(
    val extensionId: String,
    val source: RulesetSource,
    val rulesetId: String? = null,
)

/** A concrete rule after validation, including the ruleset that owns it. */
data class RuleRef(
    val extensionId: String,
    val source: RulesetSource,
    val rulesetId: String?,
    val ruleId: Int,
)

/** A validated ruleset produced by [DnrRuleParser]. */
data class ValidatedRuleset(
    val key: RulesetKey,
    val rules: List<DnrRule>,
)

enum class HeaderOperationType(val wireName: String) {
    SET("set"),
    APPEND("append"),
    REMOVE("remove"),
    ;

    companion object {
        fun fromWireName(value: String): HeaderOperationType? = entries.firstOrNull { it.wireName == value }
    }
}

/**
 * One header modification. [header] is normalized to ASCII lowercase, matching Chrome's
 * requirement that declarativeNetRequest header names be lowercase.
 */
data class HeaderOperation(
    val header: String,
    val operation: HeaderOperationType,
    val value: String? = null,
)

/**
 * One header modification together with the rule that produced it.
 *
 * Attribution is mandatory: before applying an operation a host must re-check the extension's
 * live permission, enablement and install generation, because rules can be revoked or replaced
 * between decision and application.
 */
data class AttributedHeaderOperation(
    val rule: RuleRef,
    val operation: HeaderOperation,
)

sealed interface DnrAction {
    data object Block : DnrAction

    data object Allow : DnrAction

    data object AllowAllRequests : DnrAction

    data object UpgradeScheme : DnrAction

    data class Redirect(val url: String) : DnrAction

    data class ModifyHeaders(
        val requestHeaders: List<HeaderOperation> = emptyList(),
        val responseHeaders: List<HeaderOperation> = emptyList(),
    ) : DnrAction
}

/**
 * A validated condition. [resourceTypes] already contains the effective set:
 *
 * - explicit `resourceTypes` (non-empty, mutually exclusive with excluded),
 * - otherwise all types minus `excludedResourceTypes`,
 * - otherwise every type except [ResourceType.MAIN_FRAME].
 */
data class DnrRuleCondition(
    val urlMatcher: DnrUrlMatcher,
    val requestDomains: List<String> = emptyList(),
    val excludedRequestDomains: List<String> = emptyList(),
    val initiatorDomains: List<String> = emptyList(),
    val excludedInitiatorDomains: List<String> = emptyList(),
    val resourceTypes: Set<ResourceType>,
    /** Null means unrestricted; an empty set is rejected during validation. */
    val tabIds: Set<Int>? = null,
    val excludedTabIds: Set<Int> = emptySet(),
)

/** A validated DNR rule. [condition] carries the effective resource-type set. */
data class DnrRule(
    val id: Int,
    val priority: Int = 1,
    val action: DnrAction,
    val condition: DnrRuleCondition,
)
