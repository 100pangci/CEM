package dev.cem.manager

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One browser-side import at a time. Only the originating Binder session can use the draft. */
internal class HostStoreImports<Owner : Any>(
    private val scope: CoroutineScope,
    private val isAlive: (Owner) -> Boolean,
    private val prepare: suspend (extensionId: String, token: String) -> ImportPreview,
    private val commit: suspend (token: String, grants: Set<String>) -> Unit,
    private val cancel: suspend (token: String) -> Unit,
) {
    private var active: Request<Owner>? = null

    @Synchronized
    fun start(owner: Owner, id: String, extensionId: String) {
        if (!isAlive(owner)) throw ManagerFailure("IPC_SESSION")
        if (active != null) throw ManagerFailure("IMPORT_BUSY")
        val request = Request(owner, id, UUID.randomUUID().toString())
        active = request
        request.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val preview = try {
                    prepare(extensionId, request.token).also {
                        // Leave room in the shared Binder buffer for other management calls.
                        val sites = it.matches + it.excludeMatches
                        if (sites.sumOf { site -> site.length + 4 } > MAX_PREVIEW_SITE_CHARS) {
                            throw ManagerFailure("IMPORT_PREVIEW_TOO_LARGE")
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    synchronized(this@HostStoreImports) { request.error = managerErrorCode(error) }
                    delay(ERROR_LIFETIME_MS)
                    return@launch
                }
                synchronized(this@HostStoreImports) { request.preview = preview }
                delay(ManagerRepository.PREVIEW_LIFETIME_MS)
            } finally {
                synchronized(this@HostStoreImports) { if (active === request) active = null }
                withContext(NonCancellable) { cancel(request.token) }
            }
        }
        request.job.start()
    }

    @Synchronized
    fun preview(owner: Owner, id: String): ImportPreview? {
        val request = active?.takeIf { it.owner == owner && it.id == id }
            ?: throw ManagerFailure("IMPORT_PREVIEW_EXPIRED")
        request.error?.let { throw ManagerFailure(it) }
        return request.preview
    }

    suspend fun confirm(owner: Owner, id: String, grants: Set<String>) {
        val request = synchronized(this) {
            val selected = active?.takeIf { it.owner == owner && it.id == id && !it.committing }
                ?: throw ManagerFailure("IMPORT_PREVIEW_EXPIRED")
            val preview = selected.preview ?: throw ManagerFailure("IMPORT_PREVIEW_EXPIRED")
            if (!preview.requestedPermissions.containsAll(grants)) throw ManagerFailure("IPC_SCHEMA")
            selected.committing = true
            selected
        }
        try {
            commit(request.token, grants)
        } finally {
            synchronized(this) { if (active === request) active = null }
            request.job.cancel()
        }
    }

    @Synchronized
    fun discard(owner: Owner, id: String? = null) {
        val request = active?.takeIf { it.owner == owner && !it.committing && (id == null || it.id == id) } ?: return
        active = null
        request.job.cancel()
    }

    private class Request<Owner : Any>(val owner: Owner, val id: String, val token: String) {
        lateinit var job: Job
        var preview: ImportPreview? = null
        var error: String? = null
        var committing = false
    }

    private companion object {
        const val ERROR_LIFETIME_MS = 15_000L
        const val MAX_PREVIEW_SITE_CHARS = 64 * 1024
    }
}
