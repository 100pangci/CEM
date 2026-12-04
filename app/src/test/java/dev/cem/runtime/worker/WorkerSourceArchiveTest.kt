package dev.cem.runtime.worker

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkerSourceArchiveTest {
    @Test
    fun classicScriptRoundTripsWithoutExtraModuleState() {
        val source = "addEventListener('ping', () => {});".encodeToByteArray()
        val restored = WorkerSourceArchive.decode(WorkerSourceArchive.encode(WorkerScript(source, "worker.js")))

        assertEquals("worker.js", restored.name)
        assertEquals(false, restored.isModule)
        assertArrayEquals(source, restored.bytes)
        assertNull(restored.resolveModule("worker.js"))
    }

    @Test
    fun moduleGraphRoundTripsAsAnImmutableResolverSnapshot() {
        val entry = "import './lib.mjs';".encodeToByteArray()
        val library = "export const value = 42;".encodeToByteArray()
        val modules = mapOf("worker/entry.mjs" to entry, "worker/lib.mjs" to library)
        val script = WorkerScript(
            entry,
            "worker/entry.mjs",
            isModule = true,
            moduleResolver = WorkerModuleResolver { modules[it]?.copyOf() },
            moduleSources = modules,
        )

        val restored = WorkerSourceArchive.decode(WorkerSourceArchive.encode(script))
        assertEquals(true, restored.isModule)
        assertArrayEquals(entry, restored.bytes)
        assertArrayEquals(library, restored.resolveModule("worker/lib.mjs"))
        assertNull(restored.resolveModule("worker/missing.mjs"))
    }

    @Test
    fun rejectsNonCanonicalPathsAndTrailingBytes() {
        val unsafe = WorkerScript(
            "import './x';".encodeToByteArray(),
            "worker/entry.mjs",
            isModule = true,
            moduleResolver = WorkerModuleResolver { null },
            moduleSources = mapOf("worker/entry.mjs" to byteArrayOf(1), "../x" to byteArrayOf(2)),
        )
        assertThrows(IllegalArgumentException::class.java) { WorkerSourceArchive.encode(unsafe) }

        val archive = WorkerSourceArchive.encode(WorkerScript(byteArrayOf(1), "worker.js")) + byteArrayOf(0)
        assertThrows(IOException::class.java) { WorkerSourceArchive.decode(archive) }
    }
}
