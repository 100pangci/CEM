package dev.cem.network.dnr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnrEngineTest {
    private val limits = DnrLimits.DEFAULT
    private val defaultTypes: Set<ResourceType> = ResourceType.entries.toSet() - ResourceType.MAIN_FRAME

    private fun cond(
        urlFilter: String = "*",
        resourceTypes: Set<ResourceType> = defaultTypes,
        requestDomains: List<String> = emptyList(),
        excludedRequestDomains: List<String> = emptyList(),
        initiatorDomains: List<String> = emptyList(),
        excludedInitiatorDomains: List<String> = emptyList(),
        tabIds: Set<Int>? = null,
        excludedTabIds: Set<Int> = emptySet(),
    ): DnrRuleCondition = DnrRuleCondition(
        urlMatcher = DnrUrlMatcherFactory.urlFilter(urlFilter, false, limits),
        requestDomains = requestDomains,
        excludedRequestDomains = excludedRequestDomains,
        initiatorDomains = initiatorDomains,
        excludedInitiatorDomains = excludedInitiatorDomains,
        resourceTypes = resourceTypes,
        tabIds = tabIds,
        excludedTabIds = excludedTabIds,
    )

    private fun rule(
        id: Int,
        action: DnrAction,
        priority: Int = 1,
        condition: DnrRuleCondition = cond(),
    ): DnrRule = DnrRule(id = id, priority = priority, action = action, condition = condition)

    private fun newStore(vararg extensions: Pair<String, Long>): DnrRuleStore {
        val store = DnrRuleStore(limits)
        for ((extensionId, order) in extensions) store.registerExtension(extensionId, order)
        return store
    }

    private fun DnrRuleStore.put(key: RulesetKey, vararg rules: DnrRule) {
        val result = replaceRuleset(key, rules.toList())
        assertTrue("store rejected rules: $result", result is DnrStoreResult.Applied)
    }

    private fun staticKey(
        extensionId: String,
        rulesetId: String = "rules",
    ): RulesetKey = RulesetKey(extensionId, RulesetSource.STATIC, rulesetId)

    private fun sessionKey(extensionId: String): RulesetKey =
        RulesetKey(extensionId, RulesetSource.SESSION, null)

    private fun engineFor(
        store: DnrRuleStore,
        customLimits: DnrLimits = limits,
        authorized: (String) -> Boolean = { true },
    ): DeclarativeNetRequestEngine = DeclarativeNetRequestEngine(store, customLimits, authorized)

    @Test
    fun disabledDefaultAuthorizerAppliesNoRules() {
        val store = newStore()
        store.put(staticKey("a"), rule(1, DnrAction.Block, condition = cond("||example.com")))

        val unwired = DeclarativeNetRequestEngine(store, limits)
        val decision = unwired.decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertTrue(decision is DnrDecision.Allow)
        assertNull((decision as DnrDecision.Allow).matchedRule)
    }

    @Test
    fun unauthorizedExtensionsDoNotParticipateInMatchingOrConflicts() {
        val store = newStore("a" to 1L, "b" to 2L)
        store.put(staticKey("a"), rule(1, DnrAction.Block, condition = cond("||example.com")))
        store.put(
            staticKey("b"),
            rule(
                1,
                DnrAction.ModifyHeaders(
                    requestHeaders = listOf(HeaderOperation("user-agent", HeaderOperationType.SET, "b")),
                ),
            ),
        )

        val onlyA = engineFor(store, authorized = { it == "a" })
            .decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertTrue(onlyA is DnrDecision.Block)
        assertEquals("a", (onlyA as DnrDecision.Block).matchedRule.extensionId)

        val onlyB = engineFor(store, authorized = { it == "b" })
            .decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertTrue(onlyB is DnrDecision.Allow)
        val allowB = onlyB as DnrDecision.Allow
        assertNull(allowB.matchedRule)
        assertEquals(listOf("b"), allowB.headerModifications.requestHeaders.map { it.rule.extensionId })
    }

    @Test
    fun unauthorizedAllowDoesNotMaskAnAuthorizedBlock() {
        val store = newStore("a" to 1L, "b" to 2L)
        store.put(
            staticKey("a"),
            rule(1, DnrAction.Allow, priority = 100, condition = cond("||example.com")),
        )
        store.put(
            staticKey("b"),
            rule(1, DnrAction.Block, priority = 1, condition = cond("||example.com")),
        )

        val decision = engineFor(store, authorized = { it == "b" })
            .decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertTrue(decision is DnrDecision.Block)
        assertEquals("b", (decision as DnrDecision.Block).matchedRule.extensionId)
    }

    @Test
    fun defaultsToAllowWhenNothingMatches() {
        val decision = engineFor(newStore()).decide(
            RequestDetails("https://example.com/a", ResourceType.SCRIPT),
        )

        assertTrue(decision is DnrDecision.Allow)
        val allow = decision as DnrDecision.Allow
        assertNull(allow.matchedRule)
        assertTrue(allow.headerModifications.isEmpty)
    }

    @Test
    fun blockRuleMatchesAndReportsItsRuleRef() {
        val store = newStore()
        store.put(staticKey("a"), rule(1, DnrAction.Block, condition = cond("||example.com")))
        val engine = engineFor(store)

        val blocked = engine.decide(RequestDetails("https://sub.example.com/a.js", ResourceType.SCRIPT))
        assertTrue(blocked is DnrDecision.Block)
        assertEquals(1, (blocked as DnrDecision.Block).matchedRule.ruleId)
        assertEquals("a", blocked.matchedRule.extensionId)

        val allowed = engine.decide(RequestDetails("https://other.test/a.js", ResourceType.SCRIPT))
        assertTrue(allowed is DnrDecision.Allow)
    }

    @Test
    fun allowOverridesBlockWithinOneExtensionAtEqualPriority() {
        val store = newStore()
        store.put(
            staticKey("a"),
            rule(1, DnrAction.Block, priority = 5, condition = cond("||example.com")),
            rule(2, DnrAction.Allow, priority = 5, condition = cond("||example.com")),
        )

        val decision = engineFor(store).decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertTrue(decision is DnrDecision.Allow)
        assertEquals(2, (decision as DnrDecision.Allow).matchedRule?.ruleId)
    }

    @Test
    fun priorityDominatesTheActionOrder() {
        val allowWins = newStore()
        allowWins.put(
            staticKey("a"),
            rule(1, DnrAction.Block, priority = 9, condition = cond("||example.com")),
            rule(2, DnrAction.Allow, priority = 10, condition = cond("||example.com")),
        )
        val allowed = engineFor(allowWins).decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertTrue(allowed is DnrDecision.Allow)
        assertEquals(2, (allowed as DnrDecision.Allow).matchedRule?.ruleId)

        val blockWins = newStore()
        blockWins.put(
            staticKey("a"),
            rule(1, DnrAction.Block, priority = 10, condition = cond("||example.com")),
            rule(2, DnrAction.Allow, priority = 9, condition = cond("||example.com")),
        )
        val blocked = engineFor(blockWins).decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertTrue(blocked is DnrDecision.Block)
        assertEquals(1, (blocked as DnrDecision.Block).matchedRule.ruleId)
    }

    @Test
    fun crossExtensionConflictsUseChromeActionOrderThenInstallOrder() {
        val store = newStore("a" to 1L, "b" to 2L)
        store.put(staticKey("a"), rule(1, DnrAction.Allow, priority = 5, condition = cond("||example.com")))
        store.put(staticKey("b"), rule(1, DnrAction.Block, priority = 5, condition = cond("||example.com")))

        val blocked = engineFor(store).decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertTrue(blocked is DnrDecision.Block)
        assertEquals("b", (blocked as DnrDecision.Block).matchedRule.extensionId)

        val sameAction = newStore("a" to 1L, "b" to 2L)
        sameAction.put(staticKey("a"), rule(1, DnrAction.Block, priority = 5, condition = cond("||example.com")))
        sameAction.put(staticKey("b"), rule(1, DnrAction.Block, priority = 5, condition = cond("||example.com")))
        val winner = engineFor(sameAction).decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertEquals("b", (winner as DnrDecision.Block).matchedRule.extensionId)
    }

    @Test
    fun crossExtensionActionOrderIsNotOverriddenByNumericPriority() {
        val blocked = newStore("a" to 1L, "b" to 2L)
        blocked.put(
            staticKey("a"),
            rule(1, DnrAction.Allow, priority = 100, condition = cond("||example.com")),
        )
        blocked.put(
            staticKey("b"),
            rule(1, DnrAction.Block, priority = 1, condition = cond("||example.com")),
        )
        val blockDecision = engineFor(blocked).decide(
            RequestDetails("https://example.com/a", ResourceType.SCRIPT),
        )
        assertTrue(blockDecision is DnrDecision.Block)
        assertEquals("b", (blockDecision as DnrDecision.Block).matchedRule.extensionId)

        val redirected = newStore("a" to 1L, "b" to 2L)
        redirected.put(
            staticKey("a"),
            rule(1, DnrAction.Allow, priority = 100, condition = cond("||example.com")),
        )
        redirected.put(
            staticKey("b"),
            rule(
                1,
                DnrAction.Redirect("https://new.example.com/x"),
                priority = 1,
                condition = cond("||example.com"),
            ),
        )
        val redirectDecision = engineFor(redirected).decide(
            RequestDetails("https://example.com/a", ResourceType.SCRIPT),
        )
        assertTrue(redirectDecision is DnrDecision.Redirect)
        assertEquals("b", (redirectDecision as DnrDecision.Redirect).matchedRule.extensionId)
    }

    @Test
    fun reRegisteringInstallOrderChangesSameActionWinner() {
        val store = newStore("a" to 1L, "b" to 2L)
        store.put(staticKey("a"), rule(1, DnrAction.Block, priority = 5, condition = cond("||example.com")))
        store.put(staticKey("b"), rule(1, DnrAction.Block, priority = 5, condition = cond("||example.com")))

        val first = engineFor(store).decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertEquals("b", (first as DnrDecision.Block).matchedRule.extensionId)

        store.registerExtension("a", 3L)
        val second = engineFor(store).decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertEquals("a", (second as DnrDecision.Block).matchedRule.extensionId)
    }

    @Test
    fun redirectReturnsTheValidatedTarget() {
        val store = newStore()
        store.put(
            staticKey("a"),
            rule(1, DnrAction.Redirect("https://new.example.com/x"), condition = cond("||example.com")),
        )

        val decision = engineFor(store).decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertTrue(decision is DnrDecision.Redirect)
        assertEquals("https://new.example.com/x", (decision as DnrDecision.Redirect).url)
    }

    @Test
    fun upgradeSchemeOnlyAppliesToHttpRequests() {
        val store = newStore()
        store.put(staticKey("a"), rule(1, DnrAction.UpgradeScheme, condition = cond("||example.com")))
        val engine = engineFor(store)

        assertTrue(engine.decide(RequestDetails("http://example.com/a", ResourceType.SCRIPT)) is DnrDecision.UpgradeScheme)
        assertTrue(engine.decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT)) is DnrDecision.Allow)
    }

    @Test
    fun defaultResourceTypesExcludeMainFrame() {
        val store = newStore()
        store.put(staticKey("a"), rule(1, DnrAction.Block, condition = cond("||example.com")))

        assertTrue(
            engineFor(store).decide(RequestDetails("https://example.com/", ResourceType.MAIN_FRAME))
                is DnrDecision.Allow,
        )
        assertTrue(
            engineFor(store).decide(RequestDetails("https://example.com/a.js", ResourceType.SCRIPT))
                is DnrDecision.Block,
        )
    }

    @Test
    fun domainConditionsIncludeSubdomainsAndExclusionsWin() {
        val store = newStore()
        store.put(
            staticKey("a"),
            rule(1, DnrAction.Block, condition = cond(requestDomains = listOf("example.com"))),
        )
        val engine = engineFor(store)
        assertTrue(
            engine.decide(RequestDetails("https://sub.example.com/a", ResourceType.SCRIPT))
                is DnrDecision.Block,
        )
        assertTrue(
            engine.decide(RequestDetails("https://other.test/a", ResourceType.SCRIPT))
                is DnrDecision.Allow,
        )

        val excluded = newStore()
        excluded.put(
            staticKey("a"),
            rule(
                1,
                DnrAction.Block,
                condition = cond(
                    requestDomains = listOf("example.com"),
                    excludedRequestDomains = listOf("example.com"),
                ),
            ),
        )
        assertTrue(
            engineFor(excluded).decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
                is DnrDecision.Allow,
        )
    }

    @Test
    fun initiatorDomainConditionsRequireATrustedInitiator() {
        val store = newStore()
        store.put(
            staticKey("a"),
            rule(1, DnrAction.Block, condition = cond(initiatorDomains = listOf("init.test"))),
        )
        val engine = engineFor(store)

        assertTrue(
            engine.decide(
                RequestDetails(
                    "https://cdn.test/a.js",
                    ResourceType.SCRIPT,
                    initiator = "https://init.test/page",
                ),
            ) is DnrDecision.Block,
        )
        assertTrue(
            engine.decide(RequestDetails("https://cdn.test/a.js", ResourceType.SCRIPT, initiator = null))
                is DnrDecision.Allow,
        )

        val excluded = newStore()
        excluded.put(
            staticKey("a"),
            rule(
                1,
                DnrAction.Block,
                condition = cond(excludedInitiatorDomains = listOf("init.test")),
            ),
        )
        assertTrue(
            engineFor(excluded).decide(
                RequestDetails(
                    "https://cdn.test/a.js",
                    ResourceType.SCRIPT,
                    initiator = "https://init.test/page",
                ),
            ) is DnrDecision.Allow,
        )
    }

    @Test
    fun tabConditionsMatchSessionRulesAndTabIdNone() {
        val store = newStore()
        store.put(
            sessionKey("a"),
            rule(1, DnrAction.Block, condition = cond(tabIds = setOf(5))),
        )
        val engine = engineFor(store)

        assertTrue(
            engine.decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT, tabId = 5))
                is DnrDecision.Block,
        )
        assertTrue(
            engine.decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT, tabId = 6))
                is DnrDecision.Allow,
        )
        assertTrue(
            engine.decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT, tabId = TAB_ID_NONE))
                is DnrDecision.Allow,
        )
    }

    @Test
    fun allowAllRequestsCoversAnEnclosingFrameHierarchy() {
        val store = newStore()
        store.put(
            staticKey("a"),
            rule(
                1,
                DnrAction.AllowAllRequests,
                priority = 10,
                condition = cond(
                    urlFilter = "||example.com",
                    resourceTypes = setOf(ResourceType.MAIN_FRAME, ResourceType.SUB_FRAME),
                ),
            ),
            rule(2, DnrAction.Block, priority = 5, condition = cond()),
        )
        val engine = engineFor(store)

        val hierarchy = listOf(FrameDocument("https://example.com/page", ResourceType.MAIN_FRAME))
        val allowed = engine.decide(
            RequestDetails(
                url = "https://cdn.test/x.png",
                resourceType = ResourceType.IMAGE,
                initiator = "https://example.com/",
                frameHierarchy = hierarchy,
            ),
        )
        assertTrue(allowed is DnrDecision.Allow)
        assertEquals(1, (allowed as DnrDecision.Allow).matchedRule?.ruleId)

        val withoutFrame = engine.decide(
            RequestDetails(
                url = "https://cdn.test/x.png",
                resourceType = ResourceType.IMAGE,
                initiator = "https://example.com/",
            ),
        )
        assertTrue(withoutFrame is DnrDecision.Block)

        val frameRequest = engine.decide(
            RequestDetails("https://example.com/page", ResourceType.MAIN_FRAME),
        )
        assertTrue(frameRequest is DnrDecision.Allow)
        assertEquals(1, (frameRequest as DnrDecision.Allow).matchedRule?.ruleId)
    }

    @Test
    fun modifyHeadersRulesApplyEvenWithoutAPrimaryAction() {
        val store = newStore()
        store.put(
            staticKey("a"),
            rule(
                1,
                DnrAction.ModifyHeaders(
                    requestHeaders = listOf(HeaderOperation("user-agent", HeaderOperationType.SET, "cem")),
                    responseHeaders = listOf(HeaderOperation("x-test", HeaderOperationType.APPEND, "ok")),
                ),
            ),
        )

        val decision = engineFor(store).decide(RequestDetails("https://example.com/a", ResourceType.SCRIPT))
        assertTrue(decision is DnrDecision.Allow)
        val modifications = (decision as DnrDecision.Allow).headerModifications
        assertEquals(
            listOf(HeaderOperation("user-agent", HeaderOperationType.SET, "cem")),
            modifications.requestHeaders.map { it.operation },
        )
        assertEquals(
            listOf(HeaderOperation("x-test", HeaderOperationType.APPEND, "ok")),
            modifications.responseHeaders.map { it.operation },
        )
        assertEquals(listOf("a"), modifications.requestHeaders.map { it.rule.extensionId })
    }

    @Test
    fun headerConflictResolutionIsDeterministic() {
        val setThenAppend = newStore()
        setThenAppend.put(
            staticKey("a"),
            rule(
                1,
                DnrAction.ModifyHeaders(
                    requestHeaders = listOf(HeaderOperation("user-agent", HeaderOperationType.SET, "one")),
                ),
                priority = 10,
            ),
            rule(
                2,
                DnrAction.ModifyHeaders(
                    requestHeaders = listOf(HeaderOperation("user-agent", HeaderOperationType.APPEND, "two")),
                ),
                priority = 1,
            ),
        )
        val ordered = engineFor(setThenAppend).decide(
            RequestDetails("https://example.com/a", ResourceType.SCRIPT),
        ) as DnrDecision.Allow
        assertEquals(
            listOf(
                HeaderOperation("user-agent", HeaderOperationType.SET, "one"),
                HeaderOperation("user-agent", HeaderOperationType.APPEND, "two"),
            ),
            ordered.headerModifications.requestHeaders.map { it.operation },
        )

        val crossExtension = newStore("a" to 1L, "b" to 2L)
        crossExtension.put(
            staticKey("a"),
            rule(
                1,
                DnrAction.ModifyHeaders(
                    requestHeaders = listOf(HeaderOperation("user-agent", HeaderOperationType.SET, "old")),
                ),
            ),
        )
        crossExtension.put(
            staticKey("b"),
            rule(
                1,
                DnrAction.ModifyHeaders(
                    requestHeaders = listOf(HeaderOperation("user-agent", HeaderOperationType.APPEND, "new")),
                ),
            ),
        )
        val appendOnly = engineFor(crossExtension).decide(
            RequestDetails("https://example.com/a", ResourceType.SCRIPT),
        ) as DnrDecision.Allow
        assertEquals(
            listOf(HeaderOperation("user-agent", HeaderOperationType.APPEND, "new")),
            appendOnly.headerModifications.requestHeaders.map { it.operation },
        )

        val removeFirst = newStore("a" to 1L, "b" to 2L)
        removeFirst.put(
            staticKey("a"),
            rule(
                1,
                DnrAction.ModifyHeaders(
                    requestHeaders = listOf(HeaderOperation("user-agent", HeaderOperationType.SET, "old")),
                ),
            ),
        )
        removeFirst.put(
            staticKey("b"),
            rule(
                1,
                DnrAction.ModifyHeaders(
                    requestHeaders = listOf(HeaderOperation("user-agent", HeaderOperationType.REMOVE)),
                ),
            ),
        )
        val removed = engineFor(removeFirst).decide(
            RequestDetails("https://example.com/a", ResourceType.SCRIPT),
        ) as DnrDecision.Allow
        assertEquals(
            listOf(HeaderOperation("user-agent", HeaderOperationType.REMOVE)),
            removed.headerModifications.requestHeaders.map { it.operation },
        )
    }

    @Test
    fun allowingRuleSuppressesSameExtensionHeaderRulesAtEqualOrLowerPriority() {
        val store = newStore()
        store.put(
            staticKey("a"),
            rule(1, DnrAction.Allow, priority = 5, condition = cond("||example.com")),
            rule(
                2,
                DnrAction.ModifyHeaders(
                    requestHeaders = listOf(HeaderOperation("user-agent", HeaderOperationType.SET, "blocked")),
                ),
                priority = 5,
            ),
        )
        val suppressed = engineFor(store).decide(
            RequestDetails("https://example.com/a", ResourceType.SCRIPT),
        ) as DnrDecision.Allow
        assertTrue(suppressed.headerModifications.isEmpty)

        val higherPriority = newStore()
        higherPriority.put(
            staticKey("a"),
            rule(1, DnrAction.Allow, priority = 5, condition = cond("||example.com")),
            rule(
                2,
                DnrAction.ModifyHeaders(
                    requestHeaders = listOf(HeaderOperation("user-agent", HeaderOperationType.SET, "applied")),
                ),
                priority = 6,
            ),
        )
        val applied = engineFor(higherPriority).decide(
            RequestDetails("https://example.com/a", ResourceType.SCRIPT),
        ) as DnrDecision.Allow
        assertEquals(1, applied.headerModifications.requestHeaders.size)
    }

    @Test
    fun oversizedRequestUrlsFailClosed() {
        val strict = DnrLimits(maxRequestUrlChars = 16)
        val decision = engineFor(newStore(), strict).decide(
            RequestDetails("https://example.com/a", ResourceType.SCRIPT),
        )
        assertTrue(decision is DnrDecision.FailClosed)
    }

    @Test
    fun regexBudgetExhaustionFailsClosedInsteadOfAllowing() {
        val regexLimits = DnrLimits(maxRegexCharAccesses = 512)
        val matcher = DnrUrlMatcherFactory.regexFilter("(a|aa)+$", false, regexLimits)
        val store = newStore()
        store.put(
            staticKey("a"),
            rule(
                1,
                DnrAction.Block,
                condition = DnrRuleCondition(urlMatcher = matcher, resourceTypes = defaultTypes),
            ),
        )

        val decision = engineFor(store).decide(
            RequestDetails(
                "https://example.com/" + "a".repeat(1_000) + "b",
                ResourceType.SCRIPT,
            ),
        )
        assertTrue("expected FailClosed but was $decision", decision is DnrDecision.FailClosed)
    }
}
