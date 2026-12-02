package dev.cem.network.dnr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnrRuleStoreTest {
    private val limits = DnrLimits.DEFAULT
    private val defaultTypes: Set<ResourceType> = ResourceType.entries.toSet() - ResourceType.MAIN_FRAME

    private fun cond(
        urlFilter: String = "*",
        requestDomains: List<String> = emptyList(),
        tabIds: Set<Int>? = null,
    ): DnrRuleCondition = DnrRuleCondition(
        urlMatcher = DnrUrlMatcherFactory.urlFilter(urlFilter, false, limits),
        requestDomains = requestDomains,
        resourceTypes = defaultTypes,
        tabIds = tabIds,
    )

    private fun rule(
        id: Int,
        action: DnrAction = DnrAction.Block,
        condition: DnrRuleCondition = cond(),
    ): DnrRule = DnrRule(id = id, action = action, condition = condition)

    private fun staticKey(extensionId: String = "a", rulesetId: String = "rules"): RulesetKey =
        RulesetKey(extensionId, RulesetSource.STATIC, rulesetId)

    private fun dynamicKey(extensionId: String = "a"): RulesetKey =
        RulesetKey(extensionId, RulesetSource.DYNAMIC, null)

    private fun sessionKey(extensionId: String = "a"): RulesetKey =
        RulesetKey(extensionId, RulesetSource.SESSION, null)

    private fun DnrRuleStore.replace(key: RulesetKey, vararg rules: DnrRule) {
        val result = replaceRuleset(key, rules.toList())
        assertTrue("store rejected rules: $result", result is DnrStoreResult.Applied)
    }

    private fun ids(store: DnrRuleStore, key: RulesetKey): List<Int> =
        store.ruleset(key)!!.map { it.id }

    @Test
    fun replacementIsAtomicAndKeepsThePreviousRulesOnRejection() {
        val store = DnrRuleStore(limits)
        val key = staticKey()
        store.replace(key, rule(1))

        val rejected = store.replaceRuleset(key, listOf(rule(2), rule(2)))
        assertTrue(rejected is DnrStoreResult.Rejected)
        assertEquals(
            DnrIssueCode.DUPLICATE_RULE_ID,
            (rejected as DnrStoreResult.Rejected).issues.first { it.code == DnrIssueCode.DUPLICATE_RULE_ID }.code,
        )
        assertEquals(listOf(1), ids(store, key))
        assertTrue(store.candidateRefsFor("https://example.com/x").any { it.ruleId == 1 })
        assertFalse(store.candidateRefsFor("https://example.com/x").any { it.ruleId == 2 })
    }

    @Test
    fun updatesRemoveAndAddIncrementally() {
        val store = DnrRuleStore(limits)
        val key = dynamicKey()
        store.replace(key, rule(1), rule(2))

        val applied = store.updateRuleset(key, removeRuleIds = setOf(1), addRules = listOf(rule(3)))
        assertTrue(applied is DnrStoreResult.Applied)
        assertEquals(listOf(2, 3), ids(store, key))

        val duplicate = store.updateRuleset(key, removeRuleIds = emptySet(), addRules = listOf(rule(3)))
        assertTrue(duplicate is DnrStoreResult.Rejected)
        assertEquals(listOf(2, 3), ids(store, key))
    }

    @Test
    fun ruleIdsAreUniquePerRulesetButMayRepeatAcrossRulesetsAndExtensions() {
        val store = DnrRuleStore(limits)
        store.replace(staticKey(rulesetId = "one"), rule(1))
        store.replace(staticKey(rulesetId = "two"), rule(1))
        store.replace(dynamicKey(), rule(1))
        store.replace(sessionKey(), rule(1))
        store.replace(staticKey(extensionId = "b", rulesetId = "one"), rule(1))

        assertEquals(5, store.rulesetKeys().size)
        assertEquals(listOf(1), ids(store, staticKey(rulesetId = "one")))
    }

    @Test
    fun indexPrefiltersByRequiredUrlLiteral() {
        val store = DnrRuleStore(limits)
        store.replace(
            staticKey(),
            rule(1, condition = cond("||a.test")),
            rule(2, condition = cond("||b.test")),
        )

        val aCandidates = store.candidateRefsFor("https://a.test/path").map { it.ruleId }.toSet()
        assertTrue(1 in aCandidates)
        assertFalse(2 in aCandidates)

        val bCandidates = store.candidateRefsFor("https://sub.b.test/path").map { it.ruleId }.toSet()
        assertTrue(2 in bCandidates)
        assertFalse(1 in bCandidates)
    }

    @Test
    fun indexFallsBackToDomainTabAndAlwaysScannedRules() {
        val store = DnrRuleStore(limits)
        store.replace(
            staticKey(),
            rule(1, condition = cond(requestDomains = listOf("example.com"))),
        )
        store.replace(
            sessionKey(),
            rule(2, condition = cond(tabIds = setOf(5))),
        )
        val regex = DnrRuleCondition(
            urlMatcher = DnrUrlMatcherFactory.regexFilter("ad\\.js$", false, limits),
            resourceTypes = defaultTypes,
        )
        store.replace(staticKey(rulesetId = "regex"), rule(3, condition = regex))

        val matchingDomain = store.candidateRefsFor("https://sub.example.com/x").map { it.ruleId }.toSet()
        assertTrue(1 in matchingDomain)
        assertFalse(1 in store.candidateRefsFor("https://other.test/x").map { it.ruleId }.toSet())

        assertTrue(2 in store.candidateRefsFor("https://other.test/x", tabId = 5).map { it.ruleId }.toSet())
        assertFalse(2 in store.candidateRefsFor("https://other.test/x", tabId = 6).map { it.ruleId }.toSet())

        assertTrue(3 in store.candidateRefsFor("https://other.test/x").map { it.ruleId }.toSet())
    }

    @Test
    fun installOrderCanBeRegisteredAndUpdated() {
        val store = DnrRuleStore(limits)
        store.registerExtension("a", 1L)
        store.registerExtension("b", 2L)
        assertEquals(1L, store.installOrderOf("a"))
        assertEquals(2L, store.installOrderOf("b"))

        store.registerExtension("a", 5L)
        assertEquals(5L, store.installOrderOf("a"))
    }

    @Test
    fun rulesetsCanBeRemovedAndCleared() {
        val store = DnrRuleStore(limits)
        val key = staticKey()
        store.replace(key, rule(1))
        assertTrue(store.removeRuleset(key))
        assertFalse(store.removeRuleset(key))
        assertTrue(store.candidateRefsFor("https://example.com/x").isEmpty())

        store.registerExtension("a", 1L)
        store.clear()
        assertNull(store.installOrderOf("a"))
        assertTrue(store.rulesetKeys().isEmpty())
    }
}
