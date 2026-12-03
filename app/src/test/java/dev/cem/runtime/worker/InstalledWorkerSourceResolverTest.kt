package dev.cem.runtime.worker

import dev.cem.runtime.install.InstallationStore
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstalledWorkerSourceResolverTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun resolvesOnlyTheCommittedEnabledModuleGraph() {
        val store = InstallationStore(temporary.newFolder("store").toPath())
        val installed = store.installZip(modulePackage().inputStream())
        val enabled = store.setEnabled(installed.id, true)
        val resolver = InstalledWorkerSourceResolver(store)
        val ref = dev.cem.contract.InstallationRef(enabled.identity, enabled.generation)
        assertTrue(resolver.prepare(ref))
        val request = WorkerLaunch(
            ref,
            dev.cem.contract.ProfileKey("profile"),
            "worker/entry.js",
        )

        val script = resolver.resolve(request)
        assertTrue(script != null)
        assertTrue(script!!.isModule)
        assertEquals("worker/entry.js", script.name)
        assertArrayEquals("import \"./sub/helper.js\";".toByteArray(), script.bytes)
        assertArrayEquals(
            "export const ready = true;".toByteArray(),
            script.resolveModule("worker/sub/helper.js"),
        )
        assertNull(script.resolveModule("../outside.js"))
        assertNull(script.resolveModule("worker/../outside.js"))

        val disabled = store.setEnabled(enabled.id, false)
        assertFalse(resolver.prepare(dev.cem.contract.InstallationRef(disabled.identity, disabled.generation)))
        assertNull(resolver.resolve(request))
        assertFalse(disabled.enabled)
    }

    @Test
    fun refusesStaleGenerationAndNonCanonicalEntryPoints() {
        val store = InstallationStore(temporary.newFolder("store-stale").toPath())
        val installed = store.installZip(modulePackage().inputStream())
        val enabled = store.setEnabled(installed.id, true)
        val resolver = InstalledWorkerSourceResolver(store)
        val ref = dev.cem.contract.InstallationRef(enabled.identity, enabled.generation)
        assertTrue(resolver.prepare(ref))

        assertNull(resolver.resolve(WorkerLaunch(ref.copy(generation = ref.generation - 1), dev.cem.contract.ProfileKey("p"), "worker/entry.js")))
        assertNull(resolver.resolve(WorkerLaunch(ref, dev.cem.contract.ProfileKey("p"), "../entry.js")))
    }

    private fun modulePackage(): ByteArray {
        val files = mapOf(
            "manifest.json" to """{"manifest_version":3,"name":"worker module","version":"1","background":{"service_worker":"worker/entry.js","type":"module"}}""",
            "worker/entry.js" to "import \"./sub/helper.js\";",
            "worker/sub/helper.js" to "export const ready = true;",
        )
        return ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { archive ->
                files.forEach { (path, contents) ->
                    archive.putNextEntry(ZipEntry(path))
                    archive.write(contents.toByteArray())
                    archive.closeEntry()
                }
            }
        }.toByteArray()
    }
}
