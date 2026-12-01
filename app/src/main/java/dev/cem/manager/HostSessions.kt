package dev.cem.manager

/** Single active Chrome process. Binder lifetimes, not wall clock or self-reported IDs, own liveness. */
internal class HostSessions<T : Any>(
    private val report: (HostStatus?) -> Unit,
    private val onDeath: (T) -> Unit = {},
) {
    private var active: Session<T>? = null

    @Synchronized
    fun register(uid: Int, pid: Int, token: T, status: HostStatus, link: (T, () -> Unit) -> Boolean): Boolean {
        if (pid <= 0) return false
        val session = active
        if (session != null) {
            if (!owns(uid, pid, token)) return false
            report(status)
            return true
        }
        val candidate = Session(uid, pid, token)
        active = candidate
        if (!link(token) { die(candidate) } || active !== candidate) {
            if (active === candidate) active = null
            return false
        }
        report(status)
        return true
    }

    @Synchronized
    fun owns(uid: Int, pid: Int, token: T): Boolean = active?.let {
        it.uid == uid && it.pid == pid && it.token == token
    } == true

    @Synchronized
    fun callback(): T? = active?.token

    @Synchronized
    private fun die(candidate: Session<T>) {
        if (active === candidate) {
            active = null
            report(null)
            onDeath(candidate.token)
        }
    }

    private class Session<T>(val uid: Int, val pid: Int, val token: T)
}
