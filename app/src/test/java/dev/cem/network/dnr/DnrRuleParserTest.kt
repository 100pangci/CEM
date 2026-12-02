package dev.cem.network.dnr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnrRuleParserTest {
    private fun key(source: RulesetSource = RulesetSource.STATIC): RulesetKey =
        RulesetKey("extension-a", source, if (source == RulesetSource.STATIC) "rules" else null)

    private fun parse(text: String, source: RulesetSource = RulesetSource.STATIC): DnrRulesetResult =
        DnrRuleParser.parse(text, key(source))

    private fun accepted(text: String, source: RulesetSource = RulesetSource.STATIC): List<DnrRule> {
        val result = parse(text, source)
        assertTrue("expected acceptance, got $result", result is DnrRulesetResult.Accepted)
        return (result as DnrRulesetResult.Accepted).ruleset.rules
    }

    private fun assertHas(
        code: DnrIssueCode,
        text: String,
        path: String? = null,
        source: RulesetSource = RulesetSource.STATIC,
    ) {
        val result = parse(text, source)
        assertTrue("expected rejection, got $result", result is DnrRulesetResult.Rejected)
        val issues = (result as DnrRulesetResult.Rejected).issues
        assertTrue(
            "expected $code at ${path ?: "any path"} in $issues",
            issues.any { it.code == code && (path == null || it.path == path) },
        )
    }

    private fun ruleJson(
        id: Int,
        action: String,
        condition: String = """{"urlFilter":"||example.com"}""",
        priority: Int? = null,
        extra: String = "",
    ): String = buildString {
        append("{\"id\":").append(id)
        if (priority != null) append(",\"priority\":").append(priority)
        if (extra.isNotEmpty()) append(',').append(extra)
        append(",\"action\":").append(action)
        append(",\"condition\":").append(condition)
        append('}')
    }

    private fun rules(vararg rules: String): String = rules.joinToString(",", "[", "]")

    @Test
    fun acceptsEverySupportedAction() {
        val parsed = accepted(
            rules(
                ruleJson(1, """{"type":"block"}"""),
                ruleJson(2, """{"type":"allow"}"""),
                ruleJson(
                    3,
                    """{"type":"allowAllRequests"}""",
                    """{"urlFilter":"||example.com","resourceTypes":["main_frame"]}""",
                ),
                ruleJson(4, """{"type":"redirect","redirect":{"url":"https://new.example.com/x"}}"""),
                ruleJson(5, """{"type":"upgradeScheme"}"""),
                ruleJson(
                    6,
                    """{"type":"modifyHeaders","requestHeaders":[{"header":"user-agent","operation":"set","value":"cem"}],"responseHeaders":[{"header":"x-test","operation":"append","value":"ok"}]}""",
                ),
            ),
        )

        assertEquals(6, parsed.size)
        assertEquals(1, parsed[0].priority)
        assertTrue(parsed[0].action is DnrAction.Block)
        assertTrue(parsed[1].action is DnrAction.Allow)
        assertTrue(parsed[2].action is DnrAction.AllowAllRequests)
        assertEquals("https://new.example.com/x", (parsed[3].action as DnrAction.Redirect).url)
        assertTrue(parsed[4].action is DnrAction.UpgradeScheme)
        val headers = parsed[5].action as DnrAction.ModifyHeaders
        assertEquals(listOf("user-agent"), headers.requestHeaders.map { it.header })
        assertEquals(listOf("x-test"), headers.responseHeaders.map { it.header })
    }

    @Test
    fun defaultsToEveryResourceTypeExceptMainFrame() {
        val parsed = accepted(rules(ruleJson(1, """{"type":"block"}"""))).single()

        assertFalse(ResourceType.MAIN_FRAME in parsed.condition.resourceTypes)
        assertTrue(ResourceType.SCRIPT in parsed.condition.resourceTypes)
        assertTrue(ResourceType.SUB_FRAME in parsed.condition.resourceTypes)
        assertTrue(ResourceType.OTHER in parsed.condition.resourceTypes)
    }

    @Test
    fun resolvesExplicitAndExcludedResourceTypes() {
        val explicit = accepted(
            rules(
                ruleJson(
                    1,
                    """{"type":"block"}""",
                    """{"urlFilter":"||example.com","resourceTypes":["script","image"]}""",
                ),
            ),
        ).single()
        assertEquals(setOf(ResourceType.SCRIPT, ResourceType.IMAGE), explicit.condition.resourceTypes)

        val excluded = accepted(
            rules(
                ruleJson(
                    1,
                    """{"type":"block"}""",
                    """{"urlFilter":"||example.com","excludedResourceTypes":["main_frame","script"]}""",
                ),
            ),
        ).single()
        assertFalse(ResourceType.MAIN_FRAME in excluded.condition.resourceTypes)
        assertFalse(ResourceType.SCRIPT in excluded.condition.resourceTypes)
        assertTrue(ResourceType.IMAGE in excluded.condition.resourceTypes)
    }

    @Test
    fun rejectsMutuallyExclusiveFields() {
        assertHas(
            DnrIssueCode.INVALID_VALUE,
            rules(ruleJson(1, """{"type":"block"}""", """{"urlFilter":"a","regexFilter":"a"}""")),
        )
        assertHas(
            DnrIssueCode.INVALID_VALUE,
            rules(
                ruleJson(
                    1,
                    """{"type":"block"}""",
                    """{"urlFilter":"a","resourceTypes":["script"],"excludedResourceTypes":["image"]}""",
                ),
            ),
        )
    }

    @Test
    fun rejectsUnsupportedAndUnknownFieldsExplicitly() {
        assertHas(
            DnrIssueCode.UNSUPPORTED_FIELD,
            rules(
                ruleJson(
                    1,
                    """{"type":"block"}""",
                    """{"urlFilter":"a","domainType":"firstParty"}""",
                    ),
            ),
            path = "\$[0].condition.domainType",
        )
        assertHas(
            DnrIssueCode.UNKNOWN_FIELD,
            rules(ruleJson(1, """{"type":"block"}""", extra = """"mystery":true""")),
            path = "\$[0].mystery",
        )
        assertHas(
            DnrIssueCode.UNSUPPORTED_FIELD,
            rules(
                ruleJson(
                    1,
                    """{"type":"redirect","redirect":{"url":"https://a.test/x","transform":{}}}""",
                ),
            ),
            path = "\$[0].action.redirect.transform",
        )
        assertHas(
            DnrIssueCode.UNSUPPORTED_FIELD,
            rules(
                ruleJson(
                    1,
                    """{"type":"modifyHeaders","requestHeaders":[{"header":"user-agent","operation":"set","value":"x","excludedValues":["y"]}]}""",
                ),
            ),
            path = "\$[0].action.requestHeaders[0].excludedValues",
        )
    }

    @Test
    fun rejectsInvalidIdsPrioritiesAndDuplicates() {
        assertHas(DnrIssueCode.INVALID_VALUE, rules(ruleJson(0, """{"type":"block"}""")), path = "\$[0].id")
        assertHas(
            DnrIssueCode.INVALID_VALUE,
            rules(ruleJson(1, """{"type":"block"}""", priority = 0)),
            path = "\$[0].priority",
        )
        assertHas(
            DnrIssueCode.DUPLICATE_RULE_ID,
            rules(
                ruleJson(7, """{"type":"block"}"""),
                ruleJson(7, """{"type":"allow"}"""),
            ),
            path = "\$[1].id",
        )
        assertHas(
            DnrIssueCode.WRONG_TYPE,
            rules("""{"id":"1","action":{"type":"block"},"condition":{"urlFilter":"a"}}"""),
            path = "\$[0].id",
        )
    }

    @Test
    fun tabConditionsAreSessionOnlyAndValidated() {
        val sessionRule = ruleJson(
            1,
            """{"type":"block"}""",
            """{"urlFilter":"a","tabIds":[5,-1],"excludedTabIds":[6]}""",
        )
        val parsed = accepted(rules(sessionRule), source = RulesetSource.SESSION).single()
        assertEquals(setOf(5, -1), parsed.condition.tabIds)
        assertEquals(setOf(6), parsed.condition.excludedTabIds)

        assertHas(
            DnrIssueCode.TAB_ID_NOT_SESSION,
            rules(ruleJson(1, """{"type":"block"}""", """{"urlFilter":"a","tabIds":[1]}""")),
        )
        assertHas(
            DnrIssueCode.INVALID_VALUE,
            rules(ruleJson(1, """{"type":"block"}""", """{"urlFilter":"a","tabIds":[]}""")),
            source = RulesetSource.SESSION,
        )
        assertHas(
            DnrIssueCode.INVALID_TAB_ID,
            rules(ruleJson(1, """{"type":"block"}""", """{"urlFilter":"a","tabIds":[-2]}""")),
            source = RulesetSource.SESSION,
        )
    }

    @Test
    fun allowAllRequestsRequiresFrameResourceTypes() {
        assertHas(
            DnrIssueCode.INVALID_RESOURCE_TYPE,
            rules(ruleJson(1, """{"type":"allowAllRequests"}""", """{"urlFilter":"a"}""")),
        )
        assertHas(
            DnrIssueCode.INVALID_RESOURCE_TYPE,
            rules(
                ruleJson(
                    1,
                    """{"type":"allowAllRequests"}""",
                    """{"urlFilter":"a","resourceTypes":["script"]}""",
                ),
            ),
        )
        val valid = accepted(
            rules(
                ruleJson(
                    1,
                    """{"type":"allowAllRequests"}""",
                    """{"urlFilter":"a","resourceTypes":["main_frame","sub_frame"]}""",
                ),
            ),
        ).single()
        assertEquals(setOf(ResourceType.MAIN_FRAME, ResourceType.SUB_FRAME), valid.condition.resourceTypes)
    }

    @Test
    fun rejectsInvalidAndDuplicateDomains() {
        assertHas(
            DnrIssueCode.INVALID_DOMAIN,
            rules(
                ruleJson(
                    1,
                    """{"type":"block"}""",
                    """{"urlFilter":"a","requestDomains":["https://example.com"]}""",
                ),
            ),
            path = "\$[0].condition.requestDomains[0]",
        )
        assertHas(
            DnrIssueCode.INVALID_DOMAIN,
            rules(
                ruleJson(
                    1,
                    """{"type":"block"}""",
                    """{"urlFilter":"a","initiatorDomains":["*.example.com"]}""",
                ),
            ),
            path = "\$[0].condition.initiatorDomains[0]",
        )
        assertHas(
            DnrIssueCode.INVALID_VALUE,
            rules(
                ruleJson(
                    1,
                    """{"type":"block"}""",
                    """{"urlFilter":"a","requestDomains":["example.com","Example.COM"]}""",
                ),
            ),
            path = "\$[0].condition.requestDomains[1]",
        )
        assertHas(
            DnrIssueCode.INVALID_VALUE,
            rules(
                ruleJson(
                    1,
                    """{"type":"block"}""",
                    """{"urlFilter":"a","initiatorDomains":[]}""",
                ),
            ),
            path = "\$[0].condition.initiatorDomains",
        )
    }

    @Test
    fun rejectsMalformedUrlFilters() {
        assertHas(
            DnrIssueCode.INVALID_URL_FILTER,
            rules(ruleJson(1, """{"type":"block"}""", """{"urlFilter":""}""")),
        )
        assertHas(
            DnrIssueCode.INVALID_URL_FILTER,
            rules(ruleJson(1, """{"type":"block"}""", """{"urlFilter":"||*"}""")),
        )
        assertHas(
            DnrIssueCode.INVALID_URL_FILTER,
            rules(ruleJson(1, """{"type":"block"}""", """{"urlFilter":"a|b"}""")),
        )
    }

    @Test
    fun rejectsUnsupportedRegexConstructs() {
        assertHas(
            DnrIssueCode.INVALID_REGEX_FILTER,
            rules(ruleJson(1, """{"type":"block"}""", """{"regexFilter":"(a)\\1"}""")),
        )
        assertHas(
            DnrIssueCode.INVALID_REGEX_FILTER,
            rules(ruleJson(1, """{"type":"block"}""", """{"regexFilter":"(?=a)"}""")),
        )
        assertHas(
            DnrIssueCode.INVALID_REGEX_FILTER,
            rules(ruleJson(1, """{"type":"block"}""", """{"regexFilter":"(a+)+"}""")),
        )
        assertHas(
            DnrIssueCode.INVALID_REGEX_FILTER,
            rules(ruleJson(1, """{"type":"block"}""", """{"regexFilter":"é"}""")),
        )
        val deeplyNested = "(".repeat(80) + "a" + ")".repeat(80)
        assertHas(
            DnrIssueCode.INVALID_REGEX_FILTER,
            rules(ruleJson(1, """{"type":"block"}""", """{"regexFilter":"$deeplyNested"}""")),
        )
    }

    @Test
    fun redirectsMustUseHttpOrHttps() {
        assertHas(
            DnrIssueCode.INVALID_REDIRECT,
            rules(ruleJson(1, """{"type":"redirect","redirect":{"url":"javascript:alert(1)"}}""")),
        )
        assertHas(
            DnrIssueCode.INVALID_REDIRECT,
            rules(ruleJson(1, """{"type":"redirect","redirect":{"url":"ftp://example.com/x"}}""")),
        )
        assertHas(
            DnrIssueCode.MISSING_FIELD,
            rules(ruleJson(1, """{"type":"redirect"}""")),
        )
        assertHas(
            DnrIssueCode.UNSUPPORTED_FIELD,
            rules(
                ruleJson(
                    1,
                    """{"type":"redirect","redirect":{"extensionPath":"/x"}}""",
                ),
            ),
            path = "\$[0].action.redirect.extensionPath",
        )
    }

    @Test
    fun headerOperationsAreStrict() {
        assertHas(
            DnrIssueCode.INVALID_HEADER,
            rules(
                ruleJson(
                    1,
                    """{"type":"modifyHeaders","requestHeaders":[{"header":"x-test","operation":"append","value":"v"}]}""",
                ),
            ),
        )
        assertHas(
            DnrIssueCode.INVALID_HEADER,
            rules(
                ruleJson(
                    1,
                    """{"type":"modifyHeaders","requestHeaders":[{"header":"user-agent","operation":"remove","value":"v"}]}""",
                ),
            ),
        )
        assertHas(
            DnrIssueCode.MISSING_FIELD,
            rules(
                ruleJson(
                    1,
                    """{"type":"modifyHeaders","requestHeaders":[{"header":"user-agent","operation":"set"}]}""",
                ),
            ),
        )
        assertHas(
            DnrIssueCode.INVALID_HEADER,
            rules(
                ruleJson(
                    1,
                    """{"type":"modifyHeaders","requestHeaders":[{"header":"bad header","operation":"set","value":"v"}]}""",
                ),
            ),
        )
        assertHas(
            DnrIssueCode.INVALID_HEADER,
            rules(
                ruleJson(
                    1,
                    """{"type":"modifyHeaders","requestHeaders":[{"header":"user-agent","operation":"set","value":"a"},{"header":"user-agent","operation":"set","value":"b"}]}""",
                ),
            ),
        )

        val valid = accepted(
            rules(
                ruleJson(
                    1,
                    """{"type":"modifyHeaders","requestHeaders":[{"header":"User-Agent","operation":"append","value":"v"}],"responseHeaders":[{"header":"X-Test","operation":"append","value":"v"}]}""",
                ),
            ),
        ).single()
        val headers = valid.action as DnrAction.ModifyHeaders
        assertEquals("user-agent", headers.requestHeaders.single().header)
        assertEquals("x-test", headers.responseHeaders.single().header)
    }

    @Test
    fun rejectsDuplicateJsonKeysAndExcessiveDepth() {
        assertHas(
            DnrIssueCode.DUPLICATE_KEY,
            """[{"id":1,"id":2,"action":{"type":"block"},"condition":{"urlFilter":"a"}}]""",
        )
        assertHas(
            DnrIssueCode.LIMIT_EXCEEDED,
            "[".repeat(20) + "]".repeat(20),
        )
    }

    @Test
    fun validatesRulesetKeyShape() {
        val wrongSource = DnrRuleParser.parse(
            "[]",
            RulesetKey("extension-a", RulesetSource.DYNAMIC, "not-allowed"),
        )
        assertTrue(wrongSource is DnrRulesetResult.Rejected)
        assertEquals(
            DnrIssueCode.INVALID_KEY,
            (wrongSource as DnrRulesetResult.Rejected).issues.single().code,
        )

        val missingStaticId = DnrRuleParser.parse(
            "[]",
            RulesetKey("extension-a", RulesetSource.STATIC, null),
        )
        assertEquals(
            DnrIssueCode.INVALID_KEY,
            (missingStaticId as DnrRulesetResult.Rejected).issues.single().code,
        )
    }
}
