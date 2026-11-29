package dev.cem.manager

import dev.cem.runtime.install.InstallSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostStoreImportsTest {
    private val extensionId = "a".repeat(32)

    @Test fun onlyTheOriginatingRequestCanConfirmItsPreparedSnapshotOnce() = runBlocking {
        val owner = Any()
        val loaded = CompletableDeferred<Unit>()
        var token: String? = null
        val commits = mutableListOf<Pair<String, Set<String>>>()
        val cleared = CompletableDeferred<String>()
        val imports = HostStoreImports<Any>(this, { true }, { id, key ->
            assertEquals(extensionId, id)
            loaded.await()
            token = key
            preview(key)
        }, { key, grants -> commits += key to grants }, { cleared.complete(it) })

        imports.start(owner, "request", extensionId)
        assertNull(imports.preview(owner, "request"))
        assertFailure("IMPORT_PREVIEW_EXPIRED") { imports.confirm(owner, "request", emptySet()) }
        assertFailure("IMPORT_BUSY") { imports.start(owner, "second", extensionId) }
        assertTrue(commits.isEmpty())
        loaded.complete(Unit)
        yield()
        assertEquals(extensionId, imports.preview(owner, "request")?.extensionId)
        assertFailure("IMPORT_PREVIEW_EXPIRED") { imports.preview(Any(), "request") }
        assertFailure("IMPORT_PREVIEW_EXPIRED") { imports.confirm(Any(), "request", emptySet()) }
        assertFailure("IMPORT_PREVIEW_EXPIRED") { imports.confirm(owner, "second", emptySet()) }
        assertFailure("IPC_SCHEMA") { imports.confirm(owner, "request", setOf("unexpected")) }
        imports.discard(Any(), "request")
        imports.confirm(owner, "request", setOf("storage"))
        assertFailure("IMPORT_PREVIEW_EXPIRED") { imports.confirm(owner, "request", emptySet()) }
        assertEquals(listOf(checkNotNull(token) to setOf("storage")), commits)
        assertEquals(token, cleared.await())
    }

    @Test fun cancelDuringDownloadClearsTheRequestWithoutCommitting() = runBlocking {
        val owner = Any()
        val started = CompletableDeferred<String>()
        val cleared = CompletableDeferred<String>()
        val imports = HostStoreImports<Any>(this, { it === owner }, { _, key ->
            started.complete(key)
            awaitCancellation()
        }, { _, _ -> error("Cancellation must never commit") }, { cleared.complete(it) })

        assertFailure("IPC_SESSION") { imports.start(Any(), "request", extensionId) }
        imports.start(owner, "request", extensionId)
        val token = started.await()
        imports.discard(owner) // Same cleanup as Binder death.
        assertFailure("IMPORT_PREVIEW_EXPIRED") { imports.preview(owner, "request") }
        assertEquals(token, cleared.await())
    }

    private fun preview(token: String) = ImportPreview(
        token, "Fixture", "1", 3, setOf("storage"), emptyList(), emptyList(), emptyList(),
        null, null, InstallSource.CHROME_WEB_STORE, extensionId, emptySet(),
    )

    private suspend fun assertFailure(code: String, block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull() as? ManagerFailure
        assertEquals(code, error?.code)
    }
}
