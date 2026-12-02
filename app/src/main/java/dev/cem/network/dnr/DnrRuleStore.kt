package dev.cem.network.dnr

/**
 * Thread-safe owner of all registered rulesets across extensions and sources.
 *
 * Each extension has a single dynamic and a single session ruleset (keyed with
 * `rulesetId == null`) plus any number of static rulesets. Mutations are atomic: a rejected
 * replacement or update leaves the previous rules in place. Every successful mutation rebuilds
 * an immutable [RuleIndex], so request evaluation never scans the full rule table.
 *
 * The store deliberately knows nothing about extension permissions or install validity. It only
 * indexes validated rules that a trusted host already accepted from an installed extension.
 * Registering a ruleset does not authorize it: [DeclarativeNetRequestEngine] still requires a
 * live per-extension permission predicate before any rule participates in matching.
 */
class DnrRuleStore(
    private val limits: DnrLimits = DnrLimits.DEFAULT,
) {
    private val lock = Any()
    private val rulesets = LinkedHashMap<RulesetKey, List<RuleEntry>>()
    private val installOrders = HashMap<String, Long>()
    private var nextInstallOrder = 1L

    @Volatile
    private var index: RuleIndex = RuleIndex.build(emptyList())

    /**
     * Pins the conflict-resolution order for an extension. Larger values are considered more
     * recently installed and win same-action cross-extension ties. Call this before registering
     * rules; re-registering an existing extension updates its order and rebuilds the index.
     */
    fun registerExtension(extensionId: String, installOrder: Long) {
        require(extensionId.isNotBlank()) { "extensionId must not be blank" }
        require(installOrder > 0) { "installOrder must be positive" }
        synchronized(lock) {
            installOrders[extensionId] = installOrder
            if (installOrder >= nextInstallOrder) nextInstallOrder = installOrder + 1
            val keys = rulesets.keys.filter { it.extensionId == extensionId }
            for (key in keys) {
                val entries = rulesets[key] ?: continue
                rulesets[key] = entries.map { it.copy(installOrder = installOrder) }
            }
            rebuildIndexLocked()
        }
    }

    fun installOrderOf(extensionId: String): Long? = synchronized(lock) { installOrders[extensionId] }

    /** Atomically replaces every rule in [key]. */
    fun replaceRuleset(key: RulesetKey, rules: List<DnrRule>): DnrStoreResult {
        validateKey(key)?.let { return DnrStoreResult.Rejected(listOf(it)) }
        return synchronized(lock) {
            val issues = validateRules(key, rules)
            if (issues.isNotEmpty()) return@synchronized DnrStoreResult.Rejected(issues)
            rulesets[key] = buildEntriesLocked(key, rules)
            rebuildIndexLocked()
            DnrStoreResult.Applied(key, rules.toList())
        }
    }

    /**
     * Applies a delta to [key]: first removes [removeRuleIds], then appends [addRules]. This is
     * the incremental replacement path used by `updateDynamicRules`/`updateSessionRules`; it is
     * atomic and rejects duplicate IDs after both steps.
     */
    fun updateRuleset(
        key: RulesetKey,
        removeRuleIds: Set<Int>,
        addRules: List<DnrRule>,
    ): DnrStoreResult {
        validateKey(key)?.let { return DnrStoreResult.Rejected(listOf(it)) }
        return synchronized(lock) {
            val current = rulesets[key]?.map { it.rule } ?: emptyList()
            val merged = current.filterNot { it.id in removeRuleIds } + addRules
            val issues = validateRules(key, merged)
            if (issues.isNotEmpty()) return@synchronized DnrStoreResult.Rejected(issues)
            rulesets[key] = buildEntriesLocked(key, merged)
            rebuildIndexLocked()
            DnrStoreResult.Applied(key, merged)
        }
    }

    fun removeRuleset(key: RulesetKey): Boolean = synchronized(lock) {
        val removed = rulesets.remove(key) != null
        if (removed) rebuildIndexLocked()
        removed
    }

    /**
     * Atomically replaces every ruleset owned by [extensionId]. Entries in [replacements] are
     * all of the extension's rulesets after the call; rulesets of other extensions are untouched.
     *
     * This is the activation path after an installation snapshot, static rule resources and
     * persisted dynamic rules have all been validated. If any key or rule is invalid nothing is
     * changed. [installOrder] pins the cross-extension conflict order when supplied.
     */
    fun replaceExtensionRules(
        extensionId: String,
        replacements: Map<RulesetKey, List<DnrRule>>,
        installOrder: Long? = null,
    ): DnrStoreResult = synchronized(lock) {
        if (extensionId.isBlank() || extensionId.length > MAX_EXTENSION_ID_CHARS || extensionId.any {
                it.isWhitespace() || it.isISOControl()
            }
        ) {
            return@synchronized DnrStoreResult.Rejected(
                listOf(DnrIssue("$.extensionId", DnrIssueCode.INVALID_KEY, "extensionId must be a non-blank identifier")),
            )
        }
        if (installOrder != null && installOrder <= 0) {
            return@synchronized DnrStoreResult.Rejected(
                listOf(DnrIssue("$.installOrder", DnrIssueCode.INVALID_VALUE, "installOrder must be positive")),
            )
        }
        val issues = mutableListOf<DnrIssue>()
        for ((key, rules) in replacements) {
            if (key.extensionId != extensionId) {
                issues.add(
                    DnrIssue(
                        "$.rulesets",
                        DnrIssueCode.INVALID_KEY,
                        "ruleset key '${key.extensionId}' does not belong to extension '$extensionId'",
                    ),
                )
                continue
            }
            validateKey(key)?.let { issues.add(it) }
            issues.addAll(validateRules(key, rules))
        }
        if (issues.isNotEmpty()) return@synchronized DnrStoreResult.Rejected(issues)

        if (installOrder != null) {
            installOrders[extensionId] = installOrder
            if (installOrder >= nextInstallOrder) nextInstallOrder = installOrder + 1
        } else {
            installOrders.getOrPut(extensionId) { nextInstallOrder++ }
        }
        rulesets.keys.filter { it.extensionId == extensionId }.toList().forEach { rulesets.remove(it) }
        for ((key, rules) in replacements) {
            rulesets[key] = buildEntriesLocked(key, rules)
        }
        rebuildIndexLocked()
        DnrStoreResult.AppliedBatch(
            extensionId = extensionId,
            rulesetCount = replacements.size,
            ruleCount = replacements.values.sumOf { it.size },
        )
    }

    /** Removes every ruleset owned by [extensionId]; the pinned install order is retained. */
    fun removeExtension(extensionId: String): Boolean = synchronized(lock) {
        val keys = rulesets.keys.filter { it.extensionId == extensionId }
        if (keys.isEmpty()) return@synchronized false
        keys.forEach { rulesets.remove(it) }
        rebuildIndexLocked()
        true
    }

    /** Number of indexed rules for [extensionId], optionally restricted to one [RulesetSource]. */
    fun ruleCount(extensionId: String, source: RulesetSource? = null): Int = synchronized(lock) {
        rulesets.entries.sumOf { (key, entries) ->
            if (key.extensionId == extensionId && (source == null || key.source == source)) entries.size else 0
        }
    }

    fun clear() = synchronized(lock) {
        rulesets.clear()
        installOrders.clear()
        nextInstallOrder = 1L
        index = RuleIndex.build(emptyList())
    }

    fun ruleset(key: RulesetKey): List<DnrRule>? = synchronized(lock) { rulesets[key]?.map { it.rule } }

    fun rulesetKeys(): List<RulesetKey> = synchronized(lock) { rulesets.keys.toList() }

    /**
     * Returns the pre-filtered candidate rules for a request. The index uses a required literal
     * from `urlFilter`, or request/initiator domains or tab IDs when there is no usable literal.
     * Callers still apply the complete condition.
     */
    internal fun candidateEntries(
        url: String,
        initiator: String?,
        tabId: Int,
    ): List<RuleEntry> = index.candidates(url, initiator, tabId)

    /** Test/diagnostic view of the pre-filter stage. */
    internal fun candidateRefsFor(url: String, initiator: String? = null, tabId: Int = TAB_ID_NONE): List<RuleRef> =
        candidateEntries(url, initiator, tabId).map { it.ref }

    private fun buildEntriesLocked(key: RulesetKey, rules: List<DnrRule>): List<RuleEntry> {
        val order = installOrders.getOrPut(key.extensionId) { nextInstallOrder++ }
        return rules.map { rule ->
            RuleEntry(
                ref = RuleRef(
                    extensionId = key.extensionId,
                    source = key.source,
                    rulesetId = key.rulesetId,
                    ruleId = rule.id,
                ),
                rule = rule,
                installOrder = order,
            )
        }
    }

    private fun rebuildIndexLocked() {
        index = RuleIndex.build(rulesets.values.flatten())
    }

    private fun validateKey(key: RulesetKey): DnrIssue? {
        if (key.extensionId.isBlank() || key.extensionId.length > MAX_EXTENSION_ID_CHARS || key.extensionId.any {
                it.isWhitespace() || it.isISOControl()
            }
        ) {
            return DnrIssue("$.extensionId", DnrIssueCode.INVALID_KEY, "extensionId must be a non-blank identifier")
        }
        return when (key.source) {
            RulesetSource.STATIC -> if (key.rulesetId.isNullOrBlank()) {
                DnrIssue("$.rulesetId", DnrIssueCode.INVALID_KEY, "static rulesets require a rulesetId")
            } else {
                null
            }
            RulesetSource.DYNAMIC, RulesetSource.SESSION -> if (key.rulesetId != null) {
                DnrIssue("$.rulesetId", DnrIssueCode.INVALID_KEY, "dynamic/session rulesets must not set rulesetId")
            } else {
                null
            }
        }
    }

    private fun validateRules(key: RulesetKey, rules: List<DnrRule>): List<DnrIssue> {
        val issues = mutableListOf<DnrIssue>()
        if (rules.size > limits.maxRulesPerRuleset) {
            issues.add(
                DnrIssue(
                    "$",
                    DnrIssueCode.LIMIT_EXCEEDED,
                    "ruleset has ${rules.size} rules; limit is ${limits.maxRulesPerRuleset}",
                ),
            )
        }
        val seen = HashSet<Int>()
        rules.forEachIndexed { index, rule ->
            val path = "\$[$index]"
            if (rule.id < 1) {
                issues.add(DnrIssue("$path.id", DnrIssueCode.INVALID_VALUE, "rule id must be at least 1"))
            } else if (!seen.add(rule.id)) {
                issues.add(DnrIssue("$path.id", DnrIssueCode.DUPLICATE_RULE_ID, "duplicate rule id ${rule.id}"))
            }
            if (rule.priority < 1) {
                issues.add(DnrIssue("$path.priority", DnrIssueCode.INVALID_VALUE, "priority must be at least 1"))
            }
            if (rule.condition.resourceTypes.isEmpty()) {
                issues.add(
                    DnrIssue(
                        "$path.condition.resourceTypes",
                        DnrIssueCode.INVALID_RESOURCE_TYPE,
                        "a rule must match at least one resource type",
                    ),
                )
            }
            if (key.source != RulesetSource.SESSION &&
                (rule.condition.tabIds != null || rule.condition.excludedTabIds.isNotEmpty())
            ) {
                issues.add(
                    DnrIssue(
                        "$path.condition",
                        DnrIssueCode.TAB_ID_NOT_SESSION,
                        "tabIds and excludedTabIds are only supported for session rules",
                    ),
                )
            }
            if (rule.action is DnrAction.AllowAllRequests &&
                !rule.condition.resourceTypes.all {
                    it == ResourceType.MAIN_FRAME || it == ResourceType.SUB_FRAME
                }
            ) {
                issues.add(
                    DnrIssue(
                        "$path.condition.resourceTypes",
                        DnrIssueCode.INVALID_RESOURCE_TYPE,
                        "allowAllRequests may only target main_frame and sub_frame",
                    ),
                )
            }
        }
        return issues
    }

    private companion object {
        const val MAX_EXTENSION_ID_CHARS = 256
    }
}

/** One indexed rule plus the extension install order used for deterministic conflicts. */
internal data class RuleEntry(
    val ref: RuleRef,
    val rule: DnrRule,
    val installOrder: Long,
)

/**
 * Immutable candidate index.
 *
 * `urlFilter` rules are bucketed by the first three characters of a literal that must occur in
 * any matching URL. Looking up every 3-gram of the request URL therefore reaches every rule that
 * could match, without walking unrelated buckets. Rules without a usable literal are bucketed by
 * request domain, initiator domain or tab ID; only rules with no usable field at all live in the
 * always-scanned list. Regular expressions and very short literals are intentionally
 * conservative.
 */
internal class RuleIndex private constructor(
    private val gramBuckets: Map<String, List<RuleEntry>>,
    private val alwaysScan: List<RuleEntry>,
    private val requestDomainBuckets: Map<String, List<RuleEntry>>,
    private val initiatorDomainBuckets: Map<String, List<RuleEntry>>,
    private val tabBuckets: Map<Int, List<RuleEntry>>,
) {
    fun candidates(url: String, initiator: String?, tabId: Int): List<RuleEntry> {
        val result = LinkedHashSet<RuleEntry>()
        result.addAll(alwaysScan)

        val lower = asciiLowercase(url)
        if (lower.length >= INDEX_GRAM) {
            for (start in 0..lower.length - INDEX_GRAM) {
                gramBuckets[lower.substring(start, start + INDEX_GRAM)]?.let(result::addAll)
            }
        }

        DnrHosts.hostOfUrl(url)?.let { host ->
            for (suffix in hostSuffixes(host)) {
                requestDomainBuckets[suffix]?.let(result::addAll)
            }
        }
        initiator?.let(DnrHosts::hostOfUrl)?.let { host ->
            for (suffix in hostSuffixes(host)) {
                initiatorDomainBuckets[suffix]?.let(result::addAll)
            }
        }
        tabBuckets[tabId]?.let(result::addAll)
        return result.toList()
    }

    companion object {
        private const val INDEX_GRAM = 3

        fun build(entries: List<RuleEntry>): RuleIndex {
            val grams = HashMap<String, MutableList<RuleEntry>>()
            val always = ArrayList<RuleEntry>()
            val requestDomains = HashMap<String, MutableList<RuleEntry>>()
            val initiatorDomains = HashMap<String, MutableList<RuleEntry>>()
            val tabs = HashMap<Int, MutableList<RuleEntry>>()

            for (entry in entries) {
                val condition = entry.rule.condition
                val literal = condition.urlMatcher.indexLiteral
                when {
                    literal != null && literal.length >= INDEX_GRAM ->
                        grams.getOrPut(literal.substring(0, INDEX_GRAM)) { ArrayList() }.add(entry)
                    condition.requestDomains.isNotEmpty() ->
                        for (domain in condition.requestDomains) {
                            requestDomains.getOrPut(DnrHosts.normalizeHost(domain)) { ArrayList() }.add(entry)
                        }
                    condition.initiatorDomains.isNotEmpty() ->
                        for (domain in condition.initiatorDomains) {
                            initiatorDomains.getOrPut(DnrHosts.normalizeHost(domain)) { ArrayList() }.add(entry)
                        }
                    condition.tabIds != null ->
                        for (tab in condition.tabIds) {
                            tabs.getOrPut(tab) { ArrayList() }.add(entry)
                        }
                    else -> always.add(entry)
                }
            }

            fun <K> freeze(source: Map<K, MutableList<RuleEntry>>): Map<K, List<RuleEntry>> =
                source.mapValues { (_, value) -> value.toList() }

            return RuleIndex(
                gramBuckets = freeze(grams),
                alwaysScan = always.toList(),
                requestDomainBuckets = freeze(requestDomains),
                initiatorDomainBuckets = freeze(initiatorDomains),
                tabBuckets = freeze(tabs),
            )
        }

        private fun hostSuffixes(host: String): List<String> {
            val suffixes = ArrayList<String>()
            var start = 0
            while (true) {
                suffixes.add(host.substring(start))
                val dot = host.indexOf('.', start)
                if (dot < 0) break
                start = dot + 1
            }
            return suffixes
        }
    }
}
