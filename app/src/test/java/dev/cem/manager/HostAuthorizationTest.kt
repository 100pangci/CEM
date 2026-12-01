package dev.cem.manager

import dev.cem.runtime.install.InstallSource
import org.junit.Assert.*
import org.junit.Test

class HostAuthorizationTest {
    @Test fun realUidPackageAndCurrentSigningKeyMustAllMatch() {
        val uid = 10123
        val chrome = listOf(HostProtocol.CHROME)
        val key = listOf(HostProtocol.CHROME_KEY)
        assertTrue(acceptsChromeCaller(uid, uid, chrome, key))
        assertFalse(acceptsChromeCaller(2000, uid, chrome, key)) // ADB shell
        assertFalse(acceptsChromeCaller(uid + 1, uid, chrome, key)) // isolated/other process UID
        assertFalse(acceptsChromeCaller(uid, uid, emptyList(), key))
        assertFalse(acceptsChromeCaller(uid, uid, chrome + "other.package", key))
        assertFalse(acceptsChromeCaller(uid, uid, chrome, listOf("different-key")))
        assertFalse(acceptsChromeCaller(uid, uid, chrome, key + "another-signer"))
    }

    @Test fun sessionRequiresSamePidAndHandleAndReconnectsAfterDeath() {
        val connected = mutableListOf<HostStatus?>()
        val sessions = HostSessions<Any>(connected::add)
        val original = Any()
        val next = Any()
        lateinit var die: () -> Unit
        val status = HostStatus(102, "158", 1, "AVAILABLE", "CHROME_158", "ARMED", null)
        assertTrue(sessions.register(12, 23, original, status) { _, death -> die = death; true })
        assertTrue(sessions.owns(12, 23, original))
        assertFalse(sessions.owns(12, 24, original))
        assertFalse(sessions.owns(11, 23, original))
        assertFalse(sessions.owns(12, 23, next))
        assertFalse(sessions.register(12, 24, next, status) { _, _ -> error("Must not replace a live session") })
        val newStatus = status.copy(menu = "INSERTED")
        assertTrue(sessions.register(12, 23, original, newStatus) { _, _ -> error("Must not add another recipient") })
        die()
        assertNull(sessions.callback())
        assertFalse(sessions.owns(12, 23, original))
        assertTrue(sessions.register(12, 24, next, newStatus) { _, _ -> true })
        die() // stale notification cannot disconnect the replacement
        assertSame(next, sessions.callback())
        assertEquals(listOf(status, newStatus, null, newStatus), connected)
    }

    @Test fun aChangedInstallationInvalidatesAListContinuationEvenAtTheSameCount() {
        val row = ManagedExtension(
            "a".repeat(32), "Local", "1", 3, true, emptySet(), emptySet(), emptyList(), emptyList(),
            emptyList(), null, "${"0".repeat(32)}:1", InstallSource.ZIP,
        )
        val firstPage = listOf(row).catalogDigest()
        assertArrayEquals(firstPage, listOf(row.copy()).catalogDigest())
        assertFalse(firstPage.contentEquals(listOf(row.copy(enabled = false, revision = "${"0".repeat(32)}:2")).catalogDigest()))
        assertFalse(firstPage.contentEquals(listOf(row.copy(id = "b".repeat(32))).catalogDigest()))
    }

    @Test fun deadOrUnavailableCallbackNeverAppearsConnected() {
        var status: HostStatus? = null
        val sessions = HostSessions<Any>(report = { status = it })
        val report = HostStatus(102, "158", 1, "AVAILABLE", "CHROME_158", "ARMED", null)
        assertFalse(sessions.register(12, 0, Any(), report) { _, _ -> true })
        assertFalse(sessions.register(12, 2, Any(), report) { _, _ -> false })
        assertFalse(sessions.register(12, 2, Any(), report) { _, death -> death(); true })
        assertNull(status)
        assertNull(sessions.callback())
    }
}
