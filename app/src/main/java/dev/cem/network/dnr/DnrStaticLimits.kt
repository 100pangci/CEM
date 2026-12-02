package dev.cem.network.dnr

/**
 * Hard bounds for manifest-declared static rule resources and persisted dynamic state.
 *
 * Static rulesets are read from an installation's immutable snapshot. The streaming parser
 * consumes one rule at a time, but the whole ruleset is still bounded by [maxRulesetBytes].
 * Real MV3 packages can contain rulesets close to 25 MiB (the Phase 3.0 AdGuard baseline), so
 * this limit is intentionally larger than the 8 MiB text limit used for source files.
 */
internal data class DnrStaticLimits(
    /** Maximum size of one static ruleset resource. */
    val maxRulesetBytes: Long = 32L * 1024 * 1024,
    /** Maximum number of `rule_resources` entries in one manifest. */
    val maxRulesetsPerExtension: Int = 128,
    val maxRulesetIdChars: Int = 64,
    val maxRulesetPathChars: Int = 1_024,
    /** Maximum size of one rule object after streaming capture. */
    val maxRuleChars: Int = 64 * 1024,
    /** Chrome caps enabled static rules across rulesets per extension. */
    val maxEnabledStaticRules: Int = 30_000,
    /** Bound on individually disabled static rule IDs per ruleset. */
    val maxDisabledRuleIdsPerRuleset: Int = 5_000,
    /** Chrome's combined dynamic and session rule limit. */
    val maxDynamicAndSessionRules: Int = 5_000,
    /** Maximum size of one persisted dynamic-rule document. */
    val maxPersistedStateBytes: Long = 16L * 1024 * 1024,
) {
    init {
        require(maxRulesetBytes > 0L) { "maxRulesetBytes must be positive" }
        require(maxRulesetsPerExtension > 0) { "maxRulesetsPerExtension must be positive" }
        require(maxRulesetIdChars > 0) { "maxRulesetIdChars must be positive" }
        require(maxRulesetPathChars > 0) { "maxRulesetPathChars must be positive" }
        require(maxRuleChars > 0) { "maxRuleChars must be positive" }
        require(maxEnabledStaticRules >= 0) { "maxEnabledStaticRules must not be negative" }
        require(maxDisabledRuleIdsPerRuleset >= 0) { "maxDisabledRuleIdsPerRuleset must not be negative" }
        require(maxDynamicAndSessionRules >= 0) { "maxDynamicAndSessionRules must not be negative" }
        require(maxPersistedStateBytes > 0L) { "maxPersistedStateBytes must be positive" }
    }

    companion object {
        val DEFAULT = DnrStaticLimits()
    }
}
