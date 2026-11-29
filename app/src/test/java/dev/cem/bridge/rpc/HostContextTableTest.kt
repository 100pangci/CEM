package dev.cem.bridge.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HostContextTableTest {
    private val clock = FakeClock(1_000L)
    private val maxTtlMillis = 60_000L
    private val table = HostContextTable(
        clock = clock,
        maxActiveLeases = 8,
        maxLeaseTtlMillis = maxTtlMillis,
    )
    private val installation = testInstallation()

    @Before
    fun setUp() {
        table.registerInstallation(installation)
    }

    private fun grant(
        binding: LeaseBinding = testBinding(installation = installation),
        ttlMillis: Long = 1_000L,
        world: World = World.ISOLATED,
    ): LeaseHandle = when (val result = table.provision(binding, world, ttlMillis)) {
        is LeaseGrant.Granted -> result.lease
        is LeaseGrant.Denied -> error("unexpected lease denial: ${result.reason}")
    }

    private fun denial(
        binding: LeaseBinding = testBinding(installation = installation),
        ttlMillis: Long = 1_000L,
        world: World = World.ISOLATED,
    ): LeaseDenial {
        val result = table.provision(binding, world, ttlMillis)
        assertTrue(result is LeaseGrant.Denied)
        return (result as LeaseGrant.Denied).reason
    }

    private fun authorize(
        lease: LeaseHandle,
        ingress: HostIngress = testIngress(lease.leaseId, lease.binding),
    ): ContextAuthorization = table.withLock {
        table.authorizeLocked(ingress, table.nowLocked())
    }

    private fun assertAuthorized(lease: LeaseHandle) {
        assertTrue(authorize(lease) is ContextAuthorization.Authorized)
    }

    private fun assertRejectReason(
        expected: RpcRejectReason,
        lease: LeaseHandle,
        ingress: HostIngress = testIngress(lease.leaseId, lease.binding),
    ) {
        val result = authorize(lease, ingress)
        assertTrue(result is ContextAuthorization.Rejected)
        assertEquals(expected, (result as ContextAuthorization.Rejected).reason)
    }

    @Test
    fun requiresRegisteredAndEnabledInstallation() {
        val unknown = testInstallation("extension-x", "installation-x")
        assertEquals(
            LeaseDenial.INSTALLATION_UNKNOWN,
            denial(testBinding(installation = unknown)),
        )

        assertTrue(table.setInstallationEnabled(installation, false))
        assertEquals(LeaseDenial.INSTALLATION_DISABLED, denial())

        assertTrue(table.setInstallationEnabled(installation, true))
        assertAuthorized(grant())
    }

    @Test
    fun rejectsNonIsolatedProvisioning() {
        assertEquals(LeaseDenial.WORLD_NOT_ISOLATED, denial(world = World.MAIN))
        assertEquals(LeaseDenial.WORLD_NOT_ISOLATED, denial(world = World.UNKNOWN))
    }

    @Test
    fun rejectsInvalidTtl() {
        assertEquals(LeaseDenial.INVALID_TTL, denial(ttlMillis = 0L))
        assertEquals(LeaseDenial.INVALID_TTL, denial(ttlMillis = -1L))
        assertEquals(LeaseDenial.INVALID_TTL, denial(ttlMillis = maxTtlMillis + 1L))
    }

    @Test
    fun enforcesLeaseLimitAndReclaimsRevokedLease() {
        val limited = HostContextTable(
            clock = clock,
            maxActiveLeases = 1,
            maxLeaseTtlMillis = maxTtlMillis,
        )
        limited.registerInstallation(installation)
        val binding = testBinding(installation = installation)
        val lease = (limited.provision(binding, World.ISOLATED, 1_000L) as LeaseGrant.Granted)
            .lease

        val second = limited.provision(binding, World.ISOLATED, 1_000L)
        assertEquals(LeaseDenial.LEASE_LIMIT_REACHED, (second as LeaseGrant.Denied).reason)

        assertTrue(limited.revokeLease(lease.leaseId))
        assertTrue(limited.provision(binding, World.ISOLATED, 1_000L) is LeaseGrant.Granted)
    }

    @Test
    fun purgesExpiredLeasesBeforeCheckingTheLimit() {
        val limited = HostContextTable(
            clock = clock,
            maxActiveLeases = 1,
            maxLeaseTtlMillis = maxTtlMillis,
        )
        limited.registerInstallation(installation)
        val binding = testBinding(installation = installation)
        limited.provision(binding, World.ISOLATED, 10L)

        clock.now = 1_010L
        assertTrue(limited.provision(binding, World.ISOLATED, 10L) is LeaseGrant.Granted)
    }

    @Test
    fun leaseTokensAreOpaqueAndUnique() {
        val first = grant()
        val second = grant(testBinding(document = "document-2", installation = installation))
        assertNotEquals(first.leaseId, second.leaseId)
        assertEquals("LeaseId(<opaque>)", first.leaseId.toString())
        assertFalse(first.leaseId.toString().contains(installation.installationId))
    }

    @Test
    fun rejectsAtTheExactExpiryDeadline() {
        val lease = grant(ttlMillis = 100L)
        clock.now = 1_099L
        assertAuthorized(lease)

        clock.now = 1_100L
        assertRejectReason(RpcRejectReason.EXPIRED_LEASE, lease)
    }

    @Test
    fun revokeDocumentRemovesOnlyThatDocument() {
        val firstBinding = testBinding(document = "document-1", installation = installation)
        val secondBinding = testBinding(document = "document-2", installation = installation)
        val first = grant(firstBinding)
        val second = grant(secondBinding)

        assertEquals(
            1,
            table.revokeDocument(
                firstBinding.session,
                firstBinding.frame,
                firstBinding.document,
            ),
        )
        assertRejectReason(RpcRejectReason.UNKNOWN_LEASE, first)
        assertAuthorized(second)
    }

    @Test
    fun revokeFrameRemovesEveryDocumentInTheFrame() {
        val firstBinding = testBinding(document = "a", installation = installation)
        val secondBinding = testBinding(document = "b", installation = installation)
        val first = grant(firstBinding)
        val second = grant(secondBinding)

        assertEquals(2, table.revokeFrame(firstBinding.session, firstBinding.frame))
        assertRejectReason(RpcRejectReason.UNKNOWN_LEASE, first)
        assertRejectReason(RpcRejectReason.UNKNOWN_LEASE, second)
    }

    @Test
    fun revokeProfileRemovesAllLeasesForThatProfile() {
        val firstBinding = testBinding(profile = "profile-1", installation = installation)
        val secondBinding = testBinding(profile = "profile-2", installation = installation)
        val first = grant(firstBinding)
        val second = grant(secondBinding)

        assertEquals(1, table.revokeProfile(firstBinding.profile))
        assertRejectReason(RpcRejectReason.UNKNOWN_LEASE, first)
        assertAuthorized(second)
    }

    @Test
    fun revokeSessionRemovesAllLeasesForThatSession() {
        val firstBinding = testBinding(session = "session-1", installation = installation)
        val secondBinding = testBinding(session = "session-2", installation = installation)
        val first = grant(firstBinding)
        val second = grant(secondBinding)

        assertEquals(1, table.revokeSession(firstBinding.session))
        assertRejectReason(RpcRejectReason.UNKNOWN_LEASE, first)
        assertAuthorized(second)
    }

    @Test
    fun revokeInstallationKeepsRegistrationButDropsLeases() {
        val binding = testBinding(installation = installation)
        val lease = grant(binding)

        assertEquals(1, table.revokeInstallation(installation))
        assertRejectReason(RpcRejectReason.UNKNOWN_LEASE, lease)
        assertTrue(table.isInstallationEnabled(installation))
        assertAuthorized(grant(binding))
    }

    @Test
    fun unregisterInstallationDropsRegistrationAndLeases() {
        val binding = testBinding(installation = installation)
        val lease = grant(binding)

        assertEquals(1, table.unregisterInstallation(installation))
        assertFalse(table.isInstallationEnabled(installation))
        assertRejectReason(RpcRejectReason.UNKNOWN_LEASE, lease)
        assertEquals(LeaseDenial.INSTALLATION_UNKNOWN, denial(binding))

        assertTrue(table.registerInstallation(installation))
        assertAuthorized(grant(binding))
    }

    @Test
    fun generationAdvanceRejectsOldLeaseAndAllowsFreshLease() {
        val lease = grant()
        val binding = lease.binding

        assertEquals(
            1L,
            table.advanceDocumentGeneration(
                binding.session,
                binding.frame,
                binding.document,
            ),
        )
        assertRejectReason(RpcRejectReason.GENERATION_MISMATCH, lease)
        assertAuthorized(grant(binding))
    }

    @Test
    fun generationScopesAreIndependent() {
        val firstBinding = testBinding(profile = "profile-1", installation = installation)
        val secondBinding = testBinding(profile = "profile-2", installation = installation)
        val first = grant(firstBinding)
        val second = grant(secondBinding)

        table.advanceProfileGeneration(firstBinding.profile)
        assertRejectReason(RpcRejectReason.GENERATION_MISMATCH, first)
        assertAuthorized(second)
    }

    @Test
    fun disablingInstallationReportsDisabledThenStaleGeneration() {
        val lease = grant()

        assertTrue(table.setInstallationEnabled(installation, false))
        assertRejectReason(RpcRejectReason.INSTALLATION_DISABLED, lease)

        assertTrue(table.setInstallationEnabled(installation, true))
        assertRejectReason(RpcRejectReason.GENERATION_MISMATCH, lease)
        assertAuthorized(grant())
    }

    @Test
    fun closeInvalidatesEverything() {
        val lease = grant()

        assertEquals(1, table.close())
        assertTrue(table.isClosed())
        assertEquals(LeaseDenial.TABLE_CLOSED, denial())
        assertRejectReason(RpcRejectReason.TABLE_CLOSED, lease)
    }

    @Test
    fun negativeClockFailsClosed() {
        val badClock = FakeClock(-1L)
        val target = HostContextTable(
            clock = badClock,
            maxActiveLeases = 8,
            maxLeaseTtlMillis = maxTtlMillis,
        )
        target.registerInstallation(installation)
        val binding = testBinding(installation = installation)

        val rejected = target.provision(binding, World.ISOLATED, 1_000L)
        assertEquals(LeaseDenial.CLOCK_INVALID, (rejected as LeaseGrant.Denied).reason)

        badClock.now = 1_000L
        val lease = (target.provision(binding, World.ISOLATED, 1_000L) as LeaseGrant.Granted)
            .lease
        badClock.now = -1L
        val result = target.withLock {
            target.authorizeLocked(
                testIngress(lease.leaseId, lease.binding),
                target.nowLocked(),
            )
        }
        assertEquals(
            RpcRejectReason.CLOCK_INVALID,
            (result as ContextAuthorization.Rejected).reason,
        )
    }

    @Test
    fun backwardClockCannotReviveOrExtendALease() {
        val lease = grant(ttlMillis = 10_000L)

        clock.now = 2_000L
        assertAuthorized(lease)

        clock.now = 1_500L
        val result = table.withLock {
            table.authorizeLocked(
                testIngress(lease.leaseId, lease.binding),
                table.nowLocked(),
            )
        }
        assertEquals(
            RpcRejectReason.CLOCK_INVALID,
            (result as ContextAuthorization.Rejected).reason,
        )
    }

    @Test
    fun activeLeaseCountExcludesExpiredLeases() {
        grant(ttlMillis = 10L)
        assertEquals(1, table.activeLeaseCount())

        clock.now = 1_010L
        assertEquals(0, table.activeLeaseCount())
    }
}
