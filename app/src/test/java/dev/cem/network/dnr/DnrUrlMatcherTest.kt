package dev.cem.network.dnr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DnrUrlMatcherTest {
    private val limits = DnrLimits.DEFAULT

    private fun urlFilter(source: String, caseSensitive: Boolean = false): DnrUrlMatcher =
        DnrUrlMatcherFactory.urlFilter(source, caseSensitive, limits)

    private fun regexFilter(source: String, caseSensitive: Boolean = false): DnrUrlMatcher =
        DnrUrlMatcherFactory.regexFilter(source, caseSensitive, limits)

    @Test
    fun domainAnchorMatchesTheHostAndSubdomainsAtLabelBoundaries() {
        val matcher = urlFilter("||Example.COM/path")

        assertTrue(matcher.matches("https://example.com/path"))
        assertTrue(matcher.matches("https://sub.example.com/path?x=1"))
        assertTrue(matcher.matches("HTTPS://SUB.EXAMPLE.COM/path"))
        assertFalse(matcher.matches("https://notexample.com/path"))
        assertFalse(matcher.matches("https://example.com/other"))
        assertEquals("example.com/path", matcher.indexLiteral)
    }

    @Test
    fun leadingAndTrailingPipesAnchorTheWholeUrl() {
        val start = urlFilter("|https://example.com/")
        assertTrue(start.matches("https://example.com/a"))
        assertFalse(start.matches("http://example.com/a"))
        assertFalse(start.matches("https://sub.example.com/a"))

        val exact = urlFilter("|https://example.com/a|")
        assertTrue(exact.matches("https://example.com/a"))
        assertFalse(exact.matches("https://example.com/ab"))
        assertFalse(exact.matches("https://example.com/a?x=1"))
    }

    @Test
    fun separatorMatchesPunctuationOrTheEndOfTheUrl() {
        val matcher = urlFilter("example.com^")

        assertTrue(matcher.matches("https://example.com/"))
        assertTrue(matcher.matches("https://example.com"))
        assertTrue(matcher.matches("https://example.com?x=1"))
        assertFalse(matcher.matches("https://example.com.evil/"))
    }

    @Test
    fun wildcardMatchesZeroOrMoreCharacters() {
        val matcher = urlFilter("||example.com/*/ad|")

        assertTrue(matcher.matches("https://example.com/banner/ad"))
        assertTrue(matcher.matches("https://example.com/x/y/ad"))
        assertFalse(matcher.matches("https://example.com/banner/ad.js"))
    }

    @Test
    fun urlFilterCaseSensitivityIsExplicit() {
        val insensitive = urlFilter("||Example.com")
        assertTrue(insensitive.matches("https://example.com/"))

        val sensitive = urlFilter("||Example.com", caseSensitive = true)
        assertTrue(sensitive.matches("https://Example.com/"))
        assertFalse(sensitive.matches("https://example.com/"))
    }

    @Test
    fun regularExpressionFilterPerformsSubstringMatching() {
        val matcher = regexFilter("ad\\.js$")

        assertTrue(matcher.matches("https://example.com/ad.js"))
        assertFalse(matcher.matches("https://example.com/ad.js?x=1"))
        assertFalse(matcher.matches("https://example.com/ad.jsx"))
    }

    @Test
    fun regularExpressionFilterIsCaseInsensitiveByDefault() {
        assertTrue(regexFilter("AD\\.JS$").matches("https://example.com/ad.js"))
        assertFalse(regexFilter("AD\\.JS$", caseSensitive = true).matches("https://example.com/ad.js"))
    }

    @Test
    fun rejectsRegexConstructsOutsideTheRe2Subset() {
        assertThrows(DnrMatcherException::class.java) { regexFilter("(a)\\1") }
        assertThrows(DnrMatcherException::class.java) { regexFilter("(?<=a)b") }
        assertThrows(DnrMatcherException::class.java) { regexFilter("(?<name>a)") }
        assertThrows(DnrMatcherException::class.java) { regexFilter("(a+)+") }
        assertThrows(DnrMatcherException::class.java) { regexFilter("(a{2,})*") }
        assertThrows(DnrMatcherException::class.java) { regexFilter("é") }
    }

    @Test
    fun regexEvaluationFailsClosedWhenTheWorkBudgetIsExhausted() {
        val strictLimits = DnrLimits(maxRegexCharAccesses = 512)
        val matcher = DnrUrlMatcherFactory.regexFilter("(a|aa)+$", false, strictLimits)

        assertThrows(DnrEvaluationException::class.java) {
            matcher.matches("https://example.com/" + "a".repeat(1_000) + "b")
        }
    }

    @Test
    fun shortAndWildcardOnlyFiltersExposeTheirLiteralForIndexing() {
        assertNull(urlFilter("*").indexLiteral)
        assertEquals("ab", urlFilter("ab").indexLiteral)
        assertNull(regexFilter(".*").indexLiteral)
        assertEquals("example.com", urlFilter("||example.com").indexLiteral)
    }
}
