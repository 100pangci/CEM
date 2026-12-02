package dev.cem.network.dnr

import java.io.StringReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DnrStreamingRuleParserTest {
    private val limits = DnrLimits.DEFAULT
    private val staticLimits = DnrStaticLimits.DEFAULT
    private val key = RulesetKey("extension-a", RulesetSource.STATIC, "base")

    private fun rule(id: Int, urlFilter: String = "||example.com"): String =
        """{"id":$id,"priority":1,"action":{"type":"block"},"condition":{"urlFilter":"$urlFilter","resourceTypes":["script"]}}"""

    private fun parse(
        text: String,
        customLimits: DnrLimits = limits,
        customStatic: DnrStaticLimits = staticLimits,
    ): DnrRulesetResult = DnrStreamingRuleParser.parse(StringReader(text), key, customLimits, customStatic)

    @Test
    fun parsesAStreamingArrayOfRules() {
        val result = parse("[${rule(1)}, ${rule(2)}, ${rule(3)}]")
        assertTrue(result is DnrRulesetResult.Accepted)
        val rules = (result as DnrRulesetResult.Accepted).ruleset.rules
        assertEquals(listOf(1, 2, 3), rules.map { it.id })
    }

    @Test
    fun acceptsWhitespaceAndAnEmptyArray() {
        val result = parse(" \n\t[ \r\n ] \n")
        assertTrue(result is DnrRulesetResult.Accepted)
        assertTrue((result as DnrRulesetResult.Accepted).ruleset.rules.isEmpty())
    }

    @Test
    fun enforcesTheRuleCountLimit() {
        val result = parse(
            "[${rule(1)},${rule(2)},${rule(3)}]",
            customLimits = limits.copy(maxRulesPerRuleset = 2),
        )
        assertTrue(result is DnrRulesetResult.Rejected)
        assertEquals(
            DnrIssueCode.LIMIT_EXCEEDED,
            (result as DnrRulesetResult.Rejected).issues.first().code,
        )
    }

    @Test
    fun rejectsDuplicateRuleIdsAcrossTheStream() {
        val result = parse("[${rule(7)},${rule(7)}]")
        assertTrue(result is DnrRulesetResult.Rejected)
        val issue = (result as DnrRulesetResult.Rejected).issues.first()
        assertEquals(DnrIssueCode.DUPLICATE_RULE_ID, issue.code)
        assertEquals("$[1].id", issue.path)
    }

    @Test
    fun relocatesPerRuleIssuesToTheirArrayIndex() {
        val result = parse("""[${rule(1)},{"id":2,"action":{"type":"block"},"condition":{"resourceTypes":[]}}]""")
        assertTrue(result is DnrRulesetResult.Rejected)
        val issues = (result as DnrRulesetResult.Rejected).issues
        assertTrue(issues.any { it.path.startsWith("$[1].") })
    }

    @Test
    fun rejectsMalformedTrailingAndNonArrayInputs() {
        for (text in listOf(
            "[${rule(1)}] trailing",
            "[${rule(1)},]",
            "[${rule(1)}",
            "{\"id\":1}",
            "]",
        )) {
            val result = parse(text)
            assertTrue("expected rejection for $text", result is DnrRulesetResult.Rejected)
        }
    }

    @Test
    fun enforcesThePerRuleCharacterBound() {
        val result = parse(
            "[${rule(1)}]",
            customStatic = staticLimits.copy(maxRuleChars = 32),
        )
        assertTrue(result is DnrRulesetResult.Rejected)
        assertEquals(
            DnrIssueCode.LIMIT_EXCEEDED,
            (result as DnrRulesetResult.Rejected).issues.first().code,
        )
    }

    @Test
    fun enforcesTheTotalCharacterBudget() {
        val result = parse(
            "[${rule(1)},${rule(2)}]",
            customStatic = staticLimits.copy(maxRulesetBytes = 96),
        )
        assertTrue(result is DnrRulesetResult.Rejected)
        assertEquals(
            DnrIssueCode.LIMIT_EXCEEDED,
            (result as DnrRulesetResult.Rejected).issues.first().code,
        )
    }

    @Test
    fun rejectsExcessiveNestingInASingleRule() {
        val deep = """{"id":1,"action":{"type":"block"},"condition":${"[".repeat(40)}${"]".repeat(40)}}"""
        val result = parse("[$deep]", customLimits = limits.copy(maxJsonDepth = 8))
        assertTrue(result is DnrRulesetResult.Rejected)
    }

    @Test
    fun streamsThousandsOfRulesWithoutBuildingATreeForTheWholeArray() {
        val builder = StringBuilder()
        builder.append('[')
        for (id in 1..5_000) {
            if (id > 1) builder.append(',')
            builder.append(rule(id, "||site$id.test"))
        }
        builder.append(']')
        val result = parse(builder.toString())
        assertTrue(result is DnrRulesetResult.Accepted)
        assertEquals(5_000, (result as DnrRulesetResult.Accepted).ruleset.rules.size)
    }
}
