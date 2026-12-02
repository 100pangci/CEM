package dev.cem.network.dnr

/**
 * Hard limits for untrusted declarativeNetRequest input and trusted request metadata.
 *
 * The engine never allocates or evaluates without one of these bounds. In particular
 * [maxRegexCharAccesses] bounds the amount of work a single `regexFilter` evaluation may
 * perform, so a hostile pattern cannot pin a host thread indefinitely.
 */
data class DnrLimits(
    val maxRulesPerRuleset: Int = 30_000,
    val maxRuleJsonChars: Int = 8 * 1024 * 1024,
    val maxJsonDepth: Int = 16,
    val maxUrlFilterChars: Int = 2_048,
    val maxRegexFilterChars: Int = 1_024,
    val maxRegexCharAccesses: Int = 2_000_000,
    val maxRequestUrlChars: Int = 65_536,
    val maxDomainListEntries: Int = 256,
    val maxDomainChars: Int = 253,
    val maxTabIds: Int = 256,
    val maxHeaderOperations: Int = 128,
    val maxHeaderNameChars: Int = 256,
    val maxHeaderValueChars: Int = 4_096,
    val maxRedirectUrlChars: Int = 8_192,
) {
    init {
        require(maxRulesPerRuleset > 0) { "maxRulesPerRuleset must be positive" }
        require(maxRuleJsonChars > 0) { "maxRuleJsonChars must be positive" }
        require(maxJsonDepth >= 2) { "maxJsonDepth must allow a root array and a rule object" }
        require(maxUrlFilterChars > 0) { "maxUrlFilterChars must be positive" }
        require(maxRegexFilterChars > 0) { "maxRegexFilterChars must be positive" }
        require(maxRegexCharAccesses > 0) { "maxRegexCharAccesses must be positive" }
        require(maxRequestUrlChars > 0) { "maxRequestUrlChars must be positive" }
        require(maxDomainListEntries >= 0) { "maxDomainListEntries must not be negative" }
        require(maxDomainChars > 0) { "maxDomainChars must be positive" }
        require(maxTabIds >= 0) { "maxTabIds must not be negative" }
        require(maxHeaderOperations >= 0) { "maxHeaderOperations must not be negative" }
        require(maxHeaderNameChars > 0) { "maxHeaderNameChars must be positive" }
        require(maxHeaderValueChars >= 0) { "maxHeaderValueChars must not be negative" }
        require(maxRedirectUrlChars > 0) { "maxRedirectUrlChars must be positive" }
    }

    companion object {
        val DEFAULT = DnrLimits()
    }
}
