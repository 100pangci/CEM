package dev.cem.bridge.rpc

import java.security.SecureRandom

/** Why the host was not allowed to provision a lease. Host-side diagnostic only. */
enum class LeaseDenial {
    TABLE_CLOSED,
    INSTALLATION_UNKNOWN,
    INSTALLATION_DISABLED,
    WORLD_NOT_ISOLATED,
    INVALID_TTL,
    LEASE_LIMIT_REACHED,
    CLOCK_INVALID,
    TOKEN_UNAVAILABLE,
}

sealed interface LeaseGrant {
    data class Granted(val lease: LeaseHandle) : LeaseGrant
    data class Denied(val reason: LeaseDenial) : LeaseGrant
}

/** Generation snapshot for every binding scope. Internal to the host side. */
internal data class LeaseGeneration(
    val session: Long,
    val frame: Long,
    val document: Long,
    val profile: Long,
    val installation: Long,
)

internal sealed interface ContextScope {
    data class Session(val session: TransportSessionId) : ContextScope
    data class Frame(val session: TransportSessionId, val frame: FrameKey) : ContextScope
    data class Document(
        val session: TransportSessionId,
        val frame: FrameKey,
        val document: DocumentKey,
    ) : ContextScope

    data class Profile(val profile: ProfileKey) : ContextScope
    data class Installation(val installation: ExtensionInstallation) : ContextScope
}

internal class LeaseRecord(
    val id: LeaseId,
    val binding: LeaseBinding,
    val world: World,
    val issuedAtMillis: Long,
    val expiresAtMillis: Long,
    val generation: LeaseGeneration,
) {
    var rateWindowStartMillis: Long = NO_RATE_WINDOW
    var rateCount: Int = 0

    companion object {
        const val NO_RATE_WINDOW: Long = Long.MIN_VALUE
    }
}

internal sealed interface ContextAuthorization {
    data class Authorized(val record: LeaseRecord) : ContextAuthorization
    data class Rejected(val reason: RpcRejectReason) : ContextAuthorization
}

/**
 * Host-authoritative lease and context table.
 *
 * This class has no transport and no JavaScript binding. A host adapter must call [provision]
 * after it has established a real transport session, frame, document, profile and extension
 * installation from its own mapping. The resulting opaque [LeaseId] is then associated with one
 * live transport/document by the host; it must never be placed in page-controlled data.
 *
 * Revocations are explicit and scoped. Generation snapshots catch stale mappings even if a
 * lease record has not yet been removed. All methods are serialized by one re-entrant lock.
 */
class HostContextTable(
    private val clock: RpcClock = MonotonicRpcClock,
    private val maxActiveLeases: Int = DEFAULT_MAX_ACTIVE_LEASES,
    private val maxLeaseTtlMillis: Long = DEFAULT_MAX_LEASE_TTL_MILLIS,
) {
    init {
        require(maxActiveLeases > 0) { "maxActiveLeases must be positive" }
        require(maxLeaseTtlMillis > 0L) { "maxLeaseTtlMillis must be positive" }
    }

    private val lock = Any()
    private val leases = LinkedHashMap<LeaseId, LeaseRecord>()
    private val generations = HashMap<ContextScope, Long>()
    private val installations = HashMap<ExtensionInstallation, Boolean>()
    private val secureRandom = SecureRandom()
    private var closed = false
    private var lastObservedNowMillis: Long = -1L

    internal fun <T> withLock(block: () -> T): T = synchronized(lock) { block() }

    /**
     * Observes the host clock and fails closed if it is negative or moves backwards. A backwards
     * clock must not revive an expired lease or reset a rate window.
     */
    internal fun nowLocked(): Long {
        val now = clock.nowMillis()
        if (now < 0L) return -1L
        if (lastObservedNowMillis >= 0L && now < lastObservedNowMillis) return -1L
        lastObservedNowMillis = now
        return now
    }

    /**
     * Registers an installed extension. It is disabled by default until this call succeeds.
     * Registering twice is idempotent and does not re-enable a disabled installation.
     */
    fun registerInstallation(installation: ExtensionInstallation): Boolean = withLock {
        if (closed) return@withLock false
        if (!installations.containsKey(installation)) {
            installations[installation] = true
        }
        true
    }

    /**
     * Enables or disables an already registered installation. Disabling advances the installation
     * generation, so every existing lease becomes invalid. The records are retained so the gate
     * can report a deliberate [RpcRejectReason.INSTALLATION_DISABLED] rejection; re-enabling does
     * not revive them because their generation snapshot is stale.
     */
    fun setInstallationEnabled(installation: ExtensionInstallation, enabled: Boolean): Boolean =
        withLock {
            if (closed) return@withLock false
            val previous = installations[installation] ?: return@withLock false
            if (previous == enabled) return@withLock true
            installations[installation] = enabled
            if (!enabled) {
                advanceLocked(ContextScope.Installation(installation))
            }
            true
        }

    fun isInstallationEnabled(installation: ExtensionInstallation): Boolean = withLock {
        installations[installation] == true
    }

    /**
     * Removes a registered installation and all of its leases. Unlike [setInstallationEnabled],
     * this models uninstall/forget and leaves no registration behind.
     */
    fun unregisterInstallation(installation: ExtensionInstallation): Int = withLock {
        if (closed) return@withLock 0
        if (installations.remove(installation) == null) return@withLock 0
        advanceLocked(ContextScope.Installation(installation))
        val removed = removeMatchingLocked { it.binding.installation == installation }
        pruneUnusedGenerationsLocked()
        removed
    }

    /**
     * Provisions one opaque lease after the host has authenticated all binding facts.
     *
     * Only [World.ISOLATED] is accepted. The installation must be registered and enabled. The TTL
     * must be positive and no larger than the table-wide maximum. Expired records are purged
     * before the active-lease budget is checked.
     */
    fun provision(binding: LeaseBinding, world: World, ttlMillis: Long): LeaseGrant = withLock {
        if (closed) return@withLock LeaseGrant.Denied(LeaseDenial.TABLE_CLOSED)
        val now = nowLocked()
        if (now < 0L) return@withLock LeaseGrant.Denied(LeaseDenial.CLOCK_INVALID)
        if (world != World.ISOLATED) {
            return@withLock LeaseGrant.Denied(LeaseDenial.WORLD_NOT_ISOLATED)
        }
        val enabled = installations[binding.installation]
            ?: return@withLock LeaseGrant.Denied(LeaseDenial.INSTALLATION_UNKNOWN)
        if (!enabled) return@withLock LeaseGrant.Denied(LeaseDenial.INSTALLATION_DISABLED)
        if (ttlMillis <= 0L || ttlMillis > maxLeaseTtlMillis) {
            return@withLock LeaseGrant.Denied(LeaseDenial.INVALID_TTL)
        }
        if (now > Long.MAX_VALUE - ttlMillis) {
            return@withLock LeaseGrant.Denied(LeaseDenial.INVALID_TTL)
        }

        purgeExpiredLocked(now)
        if (leases.size >= maxActiveLeases) {
            return@withLock LeaseGrant.Denied(LeaseDenial.LEASE_LIMIT_REACHED)
        }

        val leaseId = newLeaseIdLocked()
            ?: return@withLock LeaseGrant.Denied(LeaseDenial.TOKEN_UNAVAILABLE)
        val generation = LeaseGeneration(
            session = generationLocked(ContextScope.Session(binding.session)),
            frame = generationLocked(ContextScope.Frame(binding.session, binding.frame)),
            document = generationLocked(
                ContextScope.Document(binding.session, binding.frame, binding.document),
            ),
            profile = generationLocked(ContextScope.Profile(binding.profile)),
            installation = generationLocked(ContextScope.Installation(binding.installation)),
        )
        val expiresAtMillis = now + ttlMillis
        leases[leaseId] = LeaseRecord(
            id = leaseId,
            binding = binding,
            world = world,
            issuedAtMillis = now,
            expiresAtMillis = expiresAtMillis,
            generation = generation,
        )
        LeaseGrant.Granted(LeaseHandle(leaseId, binding, now, expiresAtMillis))
    }

    /**
     * Rejects a request unless the host ingress matches the lease, its generation snapshot, its
     * installation state and the isolated world. Returns the live record on success so the gate can
     * consume the per-lease rate budget under the same lock.
     */
    internal fun authorizeLocked(ingress: HostIngress, now: Long): ContextAuthorization {
        if (closed) return ContextAuthorization.Rejected(RpcRejectReason.TABLE_CLOSED)
        if (now < 0L) return ContextAuthorization.Rejected(RpcRejectReason.CLOCK_INVALID)
        val record = leases[ingress.leaseId]
            ?: return ContextAuthorization.Rejected(RpcRejectReason.UNKNOWN_LEASE)
        if (now < record.issuedAtMillis) {
            return ContextAuthorization.Rejected(RpcRejectReason.CLOCK_INVALID)
        }
        if (now >= record.expiresAtMillis) {
            return ContextAuthorization.Rejected(RpcRejectReason.EXPIRED_LEASE)
        }
        if (ingress.world == World.MAIN) {
            return ContextAuthorization.Rejected(RpcRejectReason.MAIN_WORLD)
        }
        if (ingress.world != World.ISOLATED || record.world != World.ISOLATED) {
            return ContextAuthorization.Rejected(RpcRejectReason.WORLD_NOT_ISOLATED)
        }

        val enabled = installations[record.binding.installation]
            ?: return ContextAuthorization.Rejected(RpcRejectReason.INSTALLATION_UNKNOWN)
        if (!enabled) {
            return ContextAuthorization.Rejected(RpcRejectReason.INSTALLATION_DISABLED)
        }

        if (ingress.session != record.binding.session) {
            return ContextAuthorization.Rejected(RpcRejectReason.SESSION_MISMATCH)
        }
        if (ingress.frame != record.binding.frame) {
            return ContextAuthorization.Rejected(RpcRejectReason.FRAME_MISMATCH)
        }
        if (ingress.document != record.binding.document) {
            return ContextAuthorization.Rejected(RpcRejectReason.DOCUMENT_MISMATCH)
        }
        if (ingress.profile != record.binding.profile) {
            return ContextAuthorization.Rejected(RpcRejectReason.PROFILE_MISMATCH)
        }
        if (ingress.installation != record.binding.installation) {
            return ContextAuthorization.Rejected(RpcRejectReason.EXTENSION_MISMATCH)
        }

        val expected = record.generation
        val generationMatches =
            generationLocked(ContextScope.Session(record.binding.session)) == expected.session &&
                generationLocked(
                    ContextScope.Frame(record.binding.session, record.binding.frame),
                ) == expected.frame &&
                generationLocked(
                    ContextScope.Document(
                        record.binding.session,
                        record.binding.frame,
                        record.binding.document,
                    ),
                ) == expected.document &&
                generationLocked(ContextScope.Profile(record.binding.profile)) == expected.profile &&
                generationLocked(
                    ContextScope.Installation(record.binding.installation),
                ) == expected.installation
        if (!generationMatches) {
            return ContextAuthorization.Rejected(RpcRejectReason.GENERATION_MISMATCH)
        }
        return ContextAuthorization.Authorized(record)
    }

    /**
     * Fixed-window rate limit scoped to one lease. It is consumed for every authorized request,
     * including requests that later fail strict decoding, so malformed floods cannot bypass it.
     * A backwards clock fails closed instead of resetting the window.
     */
    internal fun consumeRateLocked(
        record: LeaseRecord,
        now: Long,
        limit: RpcRateLimit,
    ): Boolean {
        if (now < 0L) return false
        val windowStart = record.rateWindowStartMillis
        if (windowStart == LeaseRecord.NO_RATE_WINDOW) {
            record.rateWindowStartMillis = now
            record.rateCount = 1
            return true
        }
        if (now < windowStart) return false
        if (now - windowStart >= limit.windowMillis) {
            record.rateWindowStartMillis = now
            record.rateCount = 1
            return true
        }
        if (record.rateCount >= limit.maxRequests) return false
        record.rateCount += 1
        return true
    }

    fun revokeLease(leaseId: LeaseId): Boolean = withLock {
        val removed = leases.remove(leaseId) != null
        if (removed) pruneUnusedGenerationsLocked()
        removed
    }

    fun revokeSession(session: TransportSessionId): Int = withLock {
        revokeScopeLocked(ContextScope.Session(session)) {
            it.binding.session == session
        }
    }

    fun revokeFrame(session: TransportSessionId, frame: FrameKey): Int = withLock {
        revokeScopeLocked(ContextScope.Frame(session, frame)) {
            it.binding.session == session && it.binding.frame == frame
        }
    }

    fun revokeDocument(
        session: TransportSessionId,
        frame: FrameKey,
        document: DocumentKey,
    ): Int = withLock {
        revokeScopeLocked(ContextScope.Document(session, frame, document)) {
            it.binding.session == session &&
                it.binding.frame == frame &&
                it.binding.document == document
        }
    }

    fun revokeProfile(profile: ProfileKey): Int = withLock {
        revokeScopeLocked(ContextScope.Profile(profile)) {
            it.binding.profile == profile
        }
    }

    fun revokeInstallation(installation: ExtensionInstallation): Int = withLock {
        revokeScopeLocked(ContextScope.Installation(installation)) {
            it.binding.installation == installation
        }
    }

    fun advanceSessionGeneration(session: TransportSessionId): Long = withLock {
        advanceLocked(ContextScope.Session(session))
    }

    fun advanceFrameGeneration(session: TransportSessionId, frame: FrameKey): Long = withLock {
        advanceLocked(ContextScope.Frame(session, frame))
    }

    fun advanceDocumentGeneration(
        session: TransportSessionId,
        frame: FrameKey,
        document: DocumentKey,
    ): Long = withLock {
        advanceLocked(ContextScope.Document(session, frame, document))
    }

    fun advanceProfileGeneration(profile: ProfileKey): Long = withLock {
        advanceLocked(ContextScope.Profile(profile))
    }

    fun advanceInstallationGeneration(installation: ExtensionInstallation): Long = withLock {
        advanceLocked(ContextScope.Installation(installation))
    }

    /** Number of leases that are not expired according to the current clock. */
    fun activeLeaseCount(): Int = withLock {
        val now = nowLocked()
        if (now < 0L) return@withLock 0
        leases.values.count { now < it.expiresAtMillis }
    }

    fun isClosed(): Boolean = withLock { closed }

    /** Terminates the whole table and invalidates every lease. Returns the number removed. */
    fun close(): Int = withLock {
        if (closed) return@withLock 0
        closed = true
        val removed = leases.size
        leases.clear()
        generations.clear()
        installations.clear()
        removed
    }

    private fun revokeScopeLocked(
        scope: ContextScope,
        predicate: (LeaseRecord) -> Boolean,
    ): Int {
        advanceLocked(scope)
        val removed = removeMatchingLocked(predicate)
        pruneUnusedGenerationsLocked()
        return removed
    }

    private fun removeMatchingLocked(predicate: (LeaseRecord) -> Boolean): Int {
        var removed = 0
        val iterator = leases.values.iterator()
        while (iterator.hasNext()) {
            if (predicate(iterator.next())) {
                iterator.remove()
                removed += 1
            }
        }
        return removed
    }

    private fun purgeExpiredLocked(now: Long) {
        var removed = false
        val iterator = leases.values.iterator()
        while (iterator.hasNext()) {
            if (now >= iterator.next().expiresAtMillis) {
                iterator.remove()
                removed = true
            }
        }
        if (removed) pruneUnusedGenerationsLocked()
    }

    private fun advanceLocked(scope: ContextScope): Long {
        val next = Math.addExact(generationLocked(scope), 1L)
        generations[scope] = next
        return next
    }

    private fun generationLocked(scope: ContextScope): Long = generations[scope] ?: 0L

    private fun matchesScope(record: LeaseRecord, scope: ContextScope): Boolean = when (scope) {
        is ContextScope.Session -> record.binding.session == scope.session
        is ContextScope.Frame ->
            record.binding.session == scope.session && record.binding.frame == scope.frame
        is ContextScope.Document ->
            record.binding.session == scope.session &&
                record.binding.frame == scope.frame &&
                record.binding.document == scope.document
        is ContextScope.Profile -> record.binding.profile == scope.profile
        is ContextScope.Installation -> record.binding.installation == scope.installation
    }

    private fun pruneUnusedGenerationsLocked() {
        if (generations.isEmpty()) return
        val iterator = generations.keys.iterator()
        while (iterator.hasNext()) {
            val scope = iterator.next()
            if (leases.values.none { matchesScope(it, scope) }) {
                iterator.remove()
            }
        }
    }

    private fun newLeaseIdLocked(): LeaseId? {
        repeat(MAX_TOKEN_ATTEMPTS) {
            val bytes = ByteArray(LEASE_TOKEN_BYTES)
            secureRandom.nextBytes(bytes)
            val builder = StringBuilder(bytes.size * 2)
            for (byte in bytes) {
                val value = byte.toInt() and 0xFF
                builder.append(HEX[(value ushr 4) and 0x0F])
                builder.append(HEX[value and 0x0F])
            }
            val candidate = LeaseId(builder.toString())
            if (!leases.containsKey(candidate)) return candidate
        }
        return null
    }

    companion object {
        const val DEFAULT_MAX_ACTIVE_LEASES: Int = 4_096
        const val DEFAULT_MAX_LEASE_TTL_MILLIS: Long = 10 * 60 * 1_000L

        private const val LEASE_TOKEN_BYTES = 32
        private const val MAX_TOKEN_ATTEMPTS = 8
        private val HEX = "0123456789abcdef".toCharArray()
    }
}
