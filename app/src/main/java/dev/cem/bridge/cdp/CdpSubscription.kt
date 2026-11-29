package dev.cem.bridge.cdp

/** Removes a listener registered with [CdpClient.addEventListener] or [CdpClient.addCloseListener]. */
class CdpSubscription internal constructor(private val unregister: () -> Unit) : AutoCloseable {
    override fun close() {
        unregister()
    }
}
