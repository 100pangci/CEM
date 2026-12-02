package dev.cem.network.dnr

/**
 * One document in the frame hierarchy that contains the current request, ordered from the
 * outermost frame to the immediate parent. The current request's own frame document is not
 * included; a main_frame/sub_frame request is evaluated directly.
 *
 * This type is constructed only by the trusted Host Backend from host-owned navigation and
 * frame state. A page or extension must never be able to supply these values.
 */
data class FrameDocument(
    val url: String,
    val resourceType: ResourceType,
    val initiator: String? = null,
) {
    init {
        require(url.isNotBlank()) { "frame URL must not be blank" }
        require(!url.any { it.isISOControl() }) { "frame URL must not contain control characters" }
        require(resourceType == ResourceType.MAIN_FRAME || resourceType == ResourceType.SUB_FRAME) {
            "frame documents must be main_frame or sub_frame"
        }
        require(initiator == null || initiator.isNotBlank()) { "frame initiator must not be blank" }
    }
}

/**
 * Structured, trusted request metadata supplied by the Host Backend.
 *
 * The engine treats [url], [initiator], [tabId] and [frameHierarchy] as host facts and never
 * derives extension permissions or identities from them. In particular, a URL string cannot
 * grant an extension a host permission, a tab, or a frame; callers must have established those
 * before constructing this value.
 */
data class RequestDetails(
    val url: String,
    val resourceType: ResourceType,
    val initiator: String? = null,
    val tabId: Int = TAB_ID_NONE,
    val frameHierarchy: List<FrameDocument> = emptyList(),
) {
    init {
        require(url.isNotBlank()) { "request URL must not be blank" }
        require(!url.any { it.isISOControl() }) { "request URL must not contain control characters" }
        require(initiator == null || initiator.isNotBlank()) { "initiator must not be blank" }
        require(tabId >= TAB_ID_NONE) { "tabId must be $TAB_ID_NONE or a non-negative tab id" }
    }
}

/** Effective header changes after deterministic conflict resolution, attributed to their rules. */
data class HeaderModifications(
    val requestHeaders: List<AttributedHeaderOperation> = emptyList(),
    val responseHeaders: List<AttributedHeaderOperation> = emptyList(),
) {
    val isEmpty: Boolean get() = requestHeaders.isEmpty() && responseHeaders.isEmpty()
}

/**
 * Result of evaluating one request. The engine only describes the decision; applying it (and
 * re-checking extension permissions, web-accessible resources and profile state) belongs to the
 * trusted request backend.
 */
sealed interface DnrDecision {
    data class Allow(
        val matchedRule: RuleRef?,
        val headerModifications: HeaderModifications,
    ) : DnrDecision

    data class Block(val matchedRule: RuleRef) : DnrDecision

    data class Redirect(
        val url: String,
        val matchedRule: RuleRef,
        val headerModifications: HeaderModifications,
    ) : DnrDecision

    data class UpgradeScheme(
        val matchedRule: RuleRef,
        val headerModifications: HeaderModifications,
    ) : DnrDecision

    /**
     * Matching could not complete safely (for example, `regexFilter` exhausted its work budget
     * or the request URL exceeded the configured maximum). The host must cancel or reject the
     * request; it must not treat this as an allow.
     */
    data class FailClosed(val reason: String) : DnrDecision
}

/**
 * Evaluates all registered rulesets for one trusted request.
 *
 * Conflict resolution follows Chromium's two-stage public semantics; a numeric priority from
 * one extension never overrides another extension's action:
 * 1. Within each extension, the highest numeric priority matching rule wins. At equal priority
 *    the order is allow/allowAllRequests > block > upgradeScheme > redirect.
 * 2. The per-extension winners are compared across extensions using
 *    block > redirect/upgradeScheme > allow/allowAllRequests. Priority is not compared again.
 * 3. Remaining ties go to the more recently installed extension, then extension ID, rule ID,
 *    source and ruleset ID. Equal-action equal-priority ordering in Chromium is otherwise
 *    unspecified; this engine defines it to keep behavior reproducible.
 * 4. A matching allow/allowAllRequests rule suppresses modifyHeaders rules from the same
 *    extension at equal or lower priority, even when another extension wins globally. Once the
 *    primary action is block, no header changes are emitted.
 *
 * [isExtensionAuthorized] must be backed by the host's live Permission Manager. It is checked
 * immediately before a rule participates in matching, allow/block selection or header planning.
 * Unauthorized extensions are ignored entirely. The default predicate denies every extension, so
 * a host that cannot supply real-time permissions leaves DNR disabled instead of accidentally
 * applying unowned rules. The engine never derives authorization from a URL or a rule field.
 */
class DeclarativeNetRequestEngine(
    private val store: DnrRuleStore,
    private val limits: DnrLimits = DnrLimits.DEFAULT,
    private val isExtensionAuthorized: (String) -> Boolean = { false },
) {
    fun decide(request: RequestDetails): DnrDecision {
        if (request.url.length > limits.maxRequestUrlChars) {
            return DnrDecision.FailClosed(
                "request URL is ${request.url.length} characters; limit is ${limits.maxRequestUrlChars}",
            )
        }
        for (document in request.frameHierarchy) {
            if (document.url.length > limits.maxRequestUrlChars) {
                return DnrDecision.FailClosed(
                    "frame URL is ${document.url.length} characters; limit is ${limits.maxRequestUrlChars}",
                )
            }
        }
        return try {
            evaluate(request)
        } catch (exception: DnrEvaluationException) {
            DnrDecision.FailClosed(exception.reason)
        }
    }

    private fun evaluate(request: RequestDetails): DnrDecision {
        val primaryCandidates = LinkedHashMap<RuleRef, Candidate>()
        val headerRules = ArrayList<RuleEntry>()

        for (entry in store.candidateEntries(request.url, request.initiator, request.tabId)) {
            if (!isExtensionAuthorized(entry.ref.extensionId)) continue
            when (val action = entry.rule.action) {
                is DnrAction.ModifyHeaders -> {
                    if (matches(entry.rule.condition, request)) headerRules.add(entry)
                }
                is DnrAction.AllowAllRequests -> {
                    if (isFrameType(request.resourceType) && matches(entry.rule.condition, request)) {
                        primaryCandidates[entry.ref] = Candidate(entry, action, null)
                    }
                }
                is DnrAction.UpgradeScheme -> {
                    if (isHttpUrl(request.url) && matches(entry.rule.condition, request)) {
                        primaryCandidates[entry.ref] = Candidate(entry, action, null)
                    }
                }
                else -> {
                    if (matches(entry.rule.condition, request)) {
                        primaryCandidates[entry.ref] = Candidate(entry, action, null)
                    }
                }
            }
        }

        // An allowAllRequests match on any enclosing frame document also covers this request.
        for (document in request.frameHierarchy) {
            val documentInitiator = document.initiator ?: request.initiator
            for (entry in store.candidateEntries(document.url, documentInitiator, request.tabId)) {
                if (entry.rule.action !is DnrAction.AllowAllRequests) continue
                if (!isExtensionAuthorized(entry.ref.extensionId)) continue
                val synthetic = RequestDetails(
                    url = document.url,
                    resourceType = document.resourceType,
                    initiator = documentInitiator,
                    tabId = request.tabId,
                )
                if (matches(entry.rule.condition, synthetic)) {
                    primaryCandidates[entry.ref] = Candidate(entry, DnrAction.AllowAllRequests, document.url)
                }
            }
        }

        // A matching allow/allowAllRequests rule suppresses header rules from the same
        // extension at equal or lower priority, independent of which extension wins globally.
        val allowPriorityByExtension = primaryCandidates.values
            .filter { it.action is DnrAction.Allow || it.action is DnrAction.AllowAllRequests }
            .groupBy { it.entry.ref.extensionId }
            .mapValues { (_, values) -> values.maxOf { it.entry.rule.priority } }
        val applicableHeaders = headerRules.filterNot { entry ->
            val allowPriority = allowPriorityByExtension[entry.ref.extensionId]
            allowPriority != null && entry.rule.priority <= allowPriority
        }

        val winner = selectWinner(primaryCandidates.values.toList())
        if (winner == null) {
            return DnrDecision.Allow(
                matchedRule = null,
                headerModifications = planHeaderModifications(applicableHeaders),
            )
        }
        val modifications = planHeaderModifications(applicableHeaders)

        return when (val action = winner.action) {
            is DnrAction.Allow, is DnrAction.AllowAllRequests ->
                DnrDecision.Allow(winner.entry.ref, modifications)
            is DnrAction.Block -> DnrDecision.Block(winner.entry.ref)
            is DnrAction.Redirect -> DnrDecision.Redirect(action.url, winner.entry.ref, modifications)
            is DnrAction.UpgradeScheme -> DnrDecision.UpgradeScheme(winner.entry.ref, modifications)
            is DnrAction.ModifyHeaders -> DnrDecision.Allow(winner.entry.ref, modifications)
        }
    }

    private fun matches(condition: DnrRuleCondition, request: RequestDetails): Boolean {
        if (request.resourceType !in condition.resourceTypes) return false
        if (!condition.urlMatcher.matches(request.url)) return false

        if (condition.requestDomains.isNotEmpty()) {
            val host = DnrHosts.hostOfUrl(request.url) ?: return false
            if (!DnrHosts.matchesAny(host, condition.requestDomains)) return false
        }
        if (condition.excludedRequestDomains.isNotEmpty()) {
            val host = DnrHosts.hostOfUrl(request.url)
            if (host != null && DnrHosts.matchesAny(host, condition.excludedRequestDomains)) return false
        }
        if (condition.initiatorDomains.isNotEmpty()) {
            val host = request.initiator?.let(DnrHosts::hostOfUrl) ?: return false
            if (!DnrHosts.matchesAny(host, condition.initiatorDomains)) return false
        }
        if (condition.excludedInitiatorDomains.isNotEmpty()) {
            val host = request.initiator?.let(DnrHosts::hostOfUrl)
            if (host != null && DnrHosts.matchesAny(host, condition.excludedInitiatorDomains)) return false
        }
        if (condition.tabIds != null && request.tabId !in condition.tabIds) return false
        if (request.tabId in condition.excludedTabIds) return false
        return true
    }

    private fun selectWinner(candidates: List<Candidate>): Candidate? {
        if (candidates.isEmpty()) return null

        // Stage 1: each extension applies its own numeric priority first. Cross-extension
        // comparison must not let one extension's priority override another's action.
        val withinExtension = compareBy<Candidate> { -it.entry.rule.priority }
            .thenBy { withinExtensionRank(it.action) }
            .thenBy { it.entry.ref.ruleId }
            .thenBy { it.entry.ref.source.ordinal }
            .thenBy { it.entry.ref.rulesetId ?: "" }
            .thenBy { it.documentUrl ?: "" }
        val perExtension = candidates.groupBy { it.entry.ref.extensionId }.values.mapNotNull { entries ->
            entries.minWithOrNull(withinExtension)
        }

        // Stage 2: compare the per-extension winners by action, then install recency.
        val acrossExtensions = compareBy<Candidate> { acrossExtensionRank(it.action) }
            .thenByDescending { it.entry.installOrder }
            .thenBy { it.entry.ref.extensionId }
            .thenBy { it.entry.ref.ruleId }
            .thenBy { it.entry.ref.source.ordinal }
            .thenBy { it.entry.ref.rulesetId ?: "" }
        return perExtension.minWithOrNull(acrossExtensions)
    }

    private fun withinExtensionRank(action: DnrAction): Int = when (action) {
        is DnrAction.Allow, is DnrAction.AllowAllRequests -> 0
        is DnrAction.Block -> 1
        is DnrAction.UpgradeScheme -> 2
        is DnrAction.Redirect -> 3
        is DnrAction.ModifyHeaders -> 4
    }

    private fun acrossExtensionRank(action: DnrAction): Int = when (action) {
        is DnrAction.Block -> 0
        is DnrAction.Redirect, is DnrAction.UpgradeScheme -> 1
        is DnrAction.Allow, is DnrAction.AllowAllRequests -> 2
        is DnrAction.ModifyHeaders -> 3
    }

    private fun planHeaderModifications(entries: List<RuleEntry>): HeaderModifications {
        if (entries.isEmpty()) return HeaderModifications()
        val ordered = entries.sortedWith(
            compareByDescending<RuleEntry> { it.installOrder }
                .thenByDescending { it.rule.priority }
                .thenBy { it.ref.extensionId }
                .thenBy { it.ref.ruleId }
                .thenBy { it.ref.source.ordinal }
                .thenBy { it.ref.rulesetId ?: "" },
        )
        val requestOperations = ArrayList<Pair<RuleEntry, HeaderOperation>>()
        val responseOperations = ArrayList<Pair<RuleEntry, HeaderOperation>>()
        for (entry in ordered) {
            val action = entry.rule.action as DnrAction.ModifyHeaders
            for (operation in action.requestHeaders) requestOperations.add(entry to operation)
            for (operation in action.responseHeaders) responseOperations.add(entry to operation)
        }
        return HeaderModifications(
            requestHeaders = planDirection(requestOperations),
            responseHeaders = planDirection(responseOperations),
        )
    }

    private fun planDirection(
        operations: List<Pair<RuleEntry, HeaderOperation>>,
    ): List<AttributedHeaderOperation> {
        val states = HashMap<String, HeaderState>()
        val output = ArrayList<AttributedHeaderOperation>()
        for ((entry, operation) in operations) {
            val state = states.getOrPut(operation.header) { HeaderState() }
            val accepted = when (state.disposition) {
                HeaderDisposition.REMOVED -> false
                HeaderDisposition.APPENDED -> operation.operation == HeaderOperationType.APPEND
                HeaderDisposition.SET_BY -> operation.operation == HeaderOperationType.APPEND &&
                    entry.ref.extensionId == state.setByExtension
                HeaderDisposition.UNTOUCHED -> true
            }
            if (!accepted) continue
            when (operation.operation) {
                HeaderOperationType.REMOVE -> {
                    state.disposition = HeaderDisposition.REMOVED
                    state.setByExtension = null
                }
                HeaderOperationType.SET -> {
                    state.disposition = HeaderDisposition.SET_BY
                    state.setByExtension = entry.ref.extensionId
                }
                HeaderOperationType.APPEND -> {
                    state.disposition = HeaderDisposition.APPENDED
                }
            }
            output.add(AttributedHeaderOperation(entry.ref, operation))
        }
        return output
    }

    private enum class HeaderDisposition {
        UNTOUCHED,
        APPENDED,
        SET_BY,
        REMOVED,
    }

    private class HeaderState {
        var disposition: HeaderDisposition = HeaderDisposition.UNTOUCHED
        var setByExtension: String? = null
    }

    private data class Candidate(
        val entry: RuleEntry,
        val action: DnrAction,
        val documentUrl: String?,
    )

    private fun isFrameType(type: ResourceType): Boolean =
        type == ResourceType.MAIN_FRAME || type == ResourceType.SUB_FRAME

    private fun isHttpUrl(url: String): Boolean = url.startsWith("http://", ignoreCase = true)
}
