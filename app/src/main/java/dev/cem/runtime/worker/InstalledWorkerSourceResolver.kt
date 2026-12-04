package dev.cem.runtime.worker

import dev.cem.contract.InstallationRef
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallPaths
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.platform.BackgroundWorkerResolver
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Preloads bounded worker source bytes from one committed generation before dispatch. The
 * WorkerManager/JNI module callback is memory-only: it never opens the snapshot file while holding
 * the worker state-machine lock or waiting inside QuickJS.
 */
internal class InstalledWorkerSourceResolver(
    private val store: InstallationStore,
) : WorkerSnapshotPreparer {
    private data class CachedWorker(
        val entryPoint: String,
        val isModule: Boolean,
        val files: Map<String, ByteArray>,
    )

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<InstallationRef, CachedWorker>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<InstallationRef, CachedWorker>?): Boolean =
            size > MAX_CACHED_GENERATIONS
    }

    override fun prepare(extension: InstalledExtension): Boolean =
        prepare(InstallationRef(extension.identity, extension.generation))

    /** Call from a bounded I/O dispatcher before sending an event to WorkerManager. */
    fun prepare(ref: InstallationRef): Boolean {
        val extension = current(ref) ?: run {
            invalidateExtension(ref.installation.extensionId)
            return false
        }
        val entryPoint = BackgroundWorkerResolver.resolve(extension) ?: return false
        if (!isCanonicalWorkerPath(entryPoint)) return false
        val background = extension.compatibility?.rawManifest?.get("background") as? JsonObject ?: return false
        val isModule = (background["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content == "module"
        synchronized(cacheLock) {
            if (cache[ref]?.let { it.entryPoint == entryPoint && it.isModule == isModule } == true) return true
        }

        // QuickJS accepts only static JavaScript modules. Preload the complete bounded JS resource
        // set so every later resolver callback is an in-memory lookup. Unrelated large JS bundles
        // may conservatively make this worker unavailable rather than introducing unbounded I/O.
        val paths = if (isModule) {
            (extension.resources.paths().filter { path ->
                path.endsWith(".js", ignoreCase = true) || path.endsWith(".mjs", ignoreCase = true)
            } + entryPoint).distinct().sorted()
        } else {
            listOf(entryPoint)
        }
        if (paths.size > MAX_MODULES) return false
        var totalBytes = 0L
        for (path in paths) {
            if (!isCanonicalWorkerPath(path)) return false
            val size = extension.resourceSize(path) ?: return false
            if (size < 0L || size > MAX_MODULE_GRAPH_BYTES - totalBytes) return false
            totalBytes += size
        }

        val files = LinkedHashMap<String, ByteArray>(paths.size)
        for (path in paths) files[path] = readUtf8(extension, path) ?: return false
        if (entryPoint !in files) return false
        val prepared = CachedWorker(entryPoint, isModule, files.mapValues { it.value.copyOf() })
        synchronized(cacheLock) {
            cache.keys.removeAll { it.installation.extensionId == ref.installation.extensionId && it != ref }
            cache[ref] = prepared
        }
        return true
    }

    override fun resolve(request: WorkerLaunch): WorkerScript? {
        val prepared = synchronized(cacheLock) { cache[request.installation] } ?: return null
        if (request.entryPoint != prepared.entryPoint) return null
        val entry = prepared.files[prepared.entryPoint]?.copyOf() ?: return null
        val moduleResolver = if (prepared.isModule) WorkerModuleResolver { path ->
            if (!isCanonicalWorkerPath(path)) null else synchronized(cacheLock) {
                cache[request.installation]?.takeIf { it.entryPoint == request.entryPoint }
                    ?.files?.get(path)?.copyOf()
            }
        } else {
            null
        }
        return try {
            WorkerScript(
                entry,
                prepared.entryPoint,
                prepared.isModule,
                moduleResolver,
                moduleSources = if (prepared.isModule) prepared.files else emptyMap(),
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override fun invalidateExtension(extensionId: String) {
        synchronized(cacheLock) {
            cache.keys.removeAll { it.installation.extensionId == extensionId }
        }
    }

    private fun current(ref: InstallationRef): InstalledExtension? = try {
        store.get(ref.installation.extensionId).takeIf {
            it.enabled && it.identity == ref.installation && it.generation == ref.generation
        }
    } catch (_: Exception) {
        null
    }

    private fun readUtf8(extension: InstalledExtension, path: String): ByteArray? {
        val size = extension.resourceSize(path) ?: return null
        if (size !in 0..MAX_MODULE_GRAPH_BYTES) return null
        val bytes = try {
            extension.readResource(path, MAX_MODULE_GRAPH_BYTES)
        } catch (_: InstallException) {
            null
        } catch (_: IOException) {
            null
        } ?: return null
        if (bytes.size.toLong() != size) return null
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            bytes
        } catch (_: Exception) {
            null
        }
    }

    private fun isCanonicalWorkerPath(path: String): Boolean {
        if (path.length !in 1..WorkerScript.MAX_NAME_CHARS || path.any { it.code !in 0x21..0x7E }) return false
        if (path.any { it in "\\%?#:" }) return false
        if (path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return false
        return try {
            InstallPaths.normalizeFilePath(path, InstallLimits()) == path
        } catch (_: InstallException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private companion object {
        const val MAX_MODULES = 128
        const val MAX_MODULE_GRAPH_BYTES = 2L * 1024 * 1024
        const val MAX_CACHED_GENERATIONS = 8
    }
}
