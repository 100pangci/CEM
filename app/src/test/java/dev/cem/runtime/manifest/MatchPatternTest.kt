package dev.cem.runtime.manifest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchPatternTest {
    @Test
    fun fixtureLoopbackPatternsMatchOnlyHttpLoopback() {
        val localhost = MatchPattern.parse("http://localhost/*")
        val loopback = MatchPattern.parse("http://127.0.0.1/*")

        assertTrue(localhost.matches("http://localhost/first.html"))
        assertTrue(localhost.matches("http://localhost:8080/first.html"))
        assertTrue(localhost.matches("http://LOCALHOST/first.html"))
        assertTrue(localhost.matches("http://localhost"))
        assertTrue(localhost.matches("http://localhost/"))
        assertFalse(localhost.matches("https://localhost/first.html"))
        assertFalse(localhost.matches("http://localhost.evil/first.html"))
        assertFalse(localhost.matches("http://evil.test/?next=http://localhost/"))
        assertFalse(localhost.matches("not a url"))

        assertTrue(loopback.matches("http://127.0.0.1:8080/first.html"))
        assertFalse(loopback.matches("http://localhost/first.html"))
        assertFalse(loopback.matches("https://127.0.0.1/first.html"))
    }

    @Test
    fun wildcardSchemeCoversHttpAndHttpsOnly() {
        val pattern = MatchPattern.parse("*://*/*")

        assertTrue(pattern.matches("http://example.test/"))
        assertTrue(pattern.matches("https://example.test/a/b?c=d#e"))
        assertTrue(pattern.matches("https://127.0.0.1:8443/"))
        assertFalse(pattern.matches("ftp://example.test/"))
        assertFalse(pattern.matches("file:///tmp/a"))
        assertFalse(pattern.matches("ws://example.test/"))
    }

    @Test
    fun subdomainWildcardIncludesBareDomain() {
        val pattern = MatchPattern.parse("https://*.example.com/*")

        assertTrue(pattern.matches("https://example.com/"))
        assertTrue(pattern.matches("https://www.example.com/"))
        assertTrue(pattern.matches("https://a.b.example.com/x"))
        assertFalse(pattern.matches("https://badexample.com/"))
        assertFalse(pattern.matches("https://example.com.evil/"))
        assertFalse(pattern.matches("http://www.example.com/"))
    }

    @Test
    fun pathWildcardMatchesAnyCharactersAndExactPathIgnoresQuery() {
        val prefix = MatchPattern.parse("http://example.com/foo*")
        assertTrue(prefix.matches("http://example.com/foo"))
        assertTrue(prefix.matches("http://example.com/foobar"))
        assertTrue(prefix.matches("http://example.com/foo/bar"))
        assertFalse(prefix.matches("http://example.com/barfoo"))

        val exact = MatchPattern.parse("http://example.com/foo")
        assertTrue(exact.matches("http://example.com/foo"))
        assertTrue(exact.matches("http://example.com/foo?bar=baz"))
        assertTrue(exact.matches("http://example.com/foo#fragment"))
        assertFalse(exact.matches("http://example.com/foo/"))
        assertFalse(exact.matches("http://example.com/foobar"))

        val all = MatchPattern.parse("http://example.com/*")
        assertTrue(all.matches("http://example.com/"))
        assertTrue(all.matches("http://example.com/a/b"))
    }

    @Test
    fun portAndUserInfoAreNotPartOfMatching() {
        val pattern = MatchPattern.parse("http://example.com/*")

        assertTrue(pattern.matches("http://example.com:8443/a"))
        assertTrue(pattern.matches("http://user:pass@example.com/a"))
        assertFalse(pattern.matches("http://user:pass@example.test/a"))
    }

    @Test
    fun ipv6LiteralIsMatchedWithoutBracketsInternally() {
        val pattern = MatchPattern.parse("http://[::1]/*")

        assertTrue(pattern.matches("http://[::1]/"))
        assertTrue(pattern.matches("http://[::1]:8080/first.html"))
        assertFalse(pattern.matches("http://[::2]/"))
        assertFalse(pattern.matches("http://127.0.0.1/"))
    }

    @Test
    fun rejectsUnsupportedOrMalformedPatterns() {
        assertRejected("", MatchPatternErrorCode.EMPTY)
        assertRejected("   ", MatchPatternErrorCode.WHITESPACE)
        assertRejected("example.com/*", MatchPatternErrorCode.MALFORMED)
        assertRejected("http://example.com", MatchPatternErrorCode.MALFORMED)
        assertRejected("http:///foo", MatchPatternErrorCode.MALFORMED)
        assertRejected("<all_urls>", MatchPatternErrorCode.UNSUPPORTED_PATTERN)
        assertRejected("file:///*", MatchPatternErrorCode.UNSUPPORTED_SCHEME)
        assertRejected("ftp://example.com/*", MatchPatternErrorCode.UNSUPPORTED_SCHEME)
        assertRejected("urn:isbn:1234", MatchPatternErrorCode.MALFORMED)
        assertRejected("ws://example.com/*", MatchPatternErrorCode.UNSUPPORTED_SCHEME)
        assertRejected("wss://example.com/*", MatchPatternErrorCode.UNSUPPORTED_SCHEME)
        assertRejected("http://example.com:8080/*", MatchPatternErrorCode.INVALID_HOST)
        assertRejected("http://user@example.com/*", MatchPatternErrorCode.INVALID_HOST)
        assertRejected("http://*foo.com/*", MatchPatternErrorCode.INVALID_HOST)
        assertRejected("http://foo.*/*", MatchPatternErrorCode.INVALID_HOST)
        assertRejected("http://foo..com/*", MatchPatternErrorCode.INVALID_HOST)
        assertRejected("http://-foo.com/*", MatchPatternErrorCode.INVALID_HOST)
        assertRejected("http://foo_bar.com/*", MatchPatternErrorCode.INVALID_HOST)
        assertRejected("http://example.com/foo?x=1", MatchPatternErrorCode.INVALID_PATH)
        assertRejected("http://example.com/foo#x", MatchPatternErrorCode.INVALID_PATH)
        assertRejected("http://example.com/a\\b", MatchPatternErrorCode.INVALID_PATH)
        assertRejected("http://example.com/" + "a".repeat(2_100), MatchPatternErrorCode.TOO_LONG)
    }

    @Test
    fun parseOrNullDoesNotThrow() {
        assertNotNull(MatchPattern.parseOrNull("http://localhost/*"))
        assertNull(MatchPattern.parseOrNull("file:///*"))
    }

    private fun assertRejected(source: String, expected: MatchPatternErrorCode) {
        val failure = try {
            MatchPattern.parse(source)
            null
        } catch (exception: InvalidMatchPatternException) {
            exception
        }
        assertNotNull("expected rejection for: $source", failure)
        assertEquals("wrong error for: $source", expected, failure!!.code)
    }
}
