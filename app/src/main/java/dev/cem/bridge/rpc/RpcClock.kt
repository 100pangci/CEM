package dev.cem.bridge.rpc

/**
 * Host-supplied time source for lease expiry and rate limiting.
 *
 * Contract: returned values are non-negative and non-decreasing. A monotonic source is strongly
 * recommended; wall-clock jumps must not be allowed to extend a lease. The core fails closed when
 * it observes a negative value or a value earlier than lease issuance.
 */
fun interface RpcClock {
    fun nowMillis(): Long
}

/**
 * Process-relative monotonic clock. It is non-negative and unaffected by wall-clock changes.
 * Lease expiry is meaningful only within the lifetime of the process that provisioned it.
 */
object MonotonicRpcClock : RpcClock {
    private val originNanos: Long = System.nanoTime()

    override fun nowMillis(): Long = (System.nanoTime() - originNanos) / 1_000_000L
}
