package dev.cem.runtime.worker

import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallPaths
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets

/** Bounded, path-checked source snapshot format sent to an isolated worker process. */
internal object WorkerSourceArchive {
    private val MAGIC = byteArrayOf(0x43, 0x45, 0x4d, 0x57) // CEMW
    private const val VERSION = 1
    private const val MAX_ARCHIVE_BYTES = 2 * 1024 * 1024 + 32 * 1024

    fun encode(script: WorkerScript): ByteArray {
        val entryPath = encodePath(script.name)
        val entryBytes = script.bytes
        val modules = script.moduleSourcesSnapshot()
        val graphBytes = if (script.isModule) {
            if (modules.isEmpty() || modules.size > WorkerScript.MAX_MODULES ||
                modules.values.sumOf { it.size.toLong() } > WorkerScript.MAX_MODULE_GRAPH_BYTES ||
                !modules.containsKey(script.name) || !modules.getValue(script.name).contentEquals(entryBytes)
            ) throw IllegalArgumentException("worker module graph is incomplete")
            modules.entries.map { (path, bytes) -> encodePath(path) to bytes }
                .sortedBy { it.first.toString(StandardCharsets.US_ASCII) }
        } else {
            if (modules.isNotEmpty()) throw IllegalArgumentException("classic worker has module sources")
            emptyList()
        }

        val buffer = ByteArrayOutputStream(minOf(MAX_ARCHIVE_BYTES, entryBytes.size + 1024))
        DataOutputStream(buffer).use { output ->
            output.write(MAGIC)
            output.writeByte(VERSION)
            output.writeByte(if (script.isModule) 1 else 0)
            writePath(output, entryPath)
            if (script.isModule) {
                output.writeShort(graphBytes.size)
                graphBytes.forEach { (path, bytes) ->
                    writePath(output, path)
                    writeBytes(output, bytes)
                }
            } else {
                writeBytes(output, entryBytes)
            }
        }
        return buffer.toByteArray().also { archive ->
            if (archive.size > MAX_ARCHIVE_BYTES) throw IllegalArgumentException("worker source archive is too large")
        }
    }

    fun decode(archive: ByteArray): WorkerScript {
        if (archive.size !in 1..MAX_ARCHIVE_BYTES) throw IOException("worker source archive size is invalid")
        val input = DataInputStream(ByteArrayInputStream(archive))
        val magic = ByteArray(MAGIC.size)
        input.readFully(magic)
        if (!magic.contentEquals(MAGIC)) throw IOException("worker source archive magic is invalid")
        if (input.readUnsignedByte() != VERSION) throw IOException("worker source archive version is unsupported")
        val flags = input.readUnsignedByte()
        if (flags !in 0..1) throw IOException("worker source archive flags are invalid")
        val isModule = flags == 1
        val entryPath = readPath(input)
        val script = if (isModule) {
            val count = input.readUnsignedShort()
            if (count !in 1..WorkerScript.MAX_MODULES) throw IOException("worker module count is invalid")
            val modules = LinkedHashMap<String, ByteArray>(count)
            var totalBytes = 0L
            repeat(count) {
                val path = readPath(input)
                val bytes = readBytes(input)
                totalBytes += bytes.size
                if (totalBytes > WorkerScript.MAX_MODULE_GRAPH_BYTES) {
                    throw IOException("worker module graph exceeds its byte limit")
                }
                if (modules.put(path, bytes) != null) throw IOException("worker module path is duplicated")
            }
            val entry = modules[entryPath] ?: throw IOException("worker entry is missing from its module graph")
            val resolver = WorkerModuleResolver { path -> modules[path]?.copyOf() }
            WorkerScript(entry, entryPath, isModule = true, moduleResolver = resolver, moduleSources = modules)
        } else {
            WorkerScript(readBytes(input), entryPath)
        }
        if (input.available() != 0) throw IOException("worker source archive has trailing bytes")
        return script
    }

    private fun writePath(output: DataOutputStream, path: ByteArray) {
        if (path.isEmpty() || path.size > WorkerScript.MAX_NAME_CHARS) {
            throw IllegalArgumentException("worker source path length is invalid")
        }
        output.writeShort(path.size)
        output.write(path)
    }

    private fun readPath(input: DataInputStream): String {
        val length = input.readUnsignedShort()
        if (length !in 1..WorkerScript.MAX_NAME_CHARS) throw IOException("worker source path length is invalid")
        val bytes = ByteArray(length)
        input.readFully(bytes)
        if (bytes.any { (it.toInt() and 0xff) !in 0x21..0x7e }) {
            throw IOException("worker source path is not printable ASCII")
        }
        val path = String(bytes, StandardCharsets.US_ASCII)
        if (!isCanonicalPath(path)) throw IOException("worker source path is not canonical")
        return path
    }

    private fun encodePath(path: String): ByteArray {
        if (!isCanonicalPath(path)) throw IllegalArgumentException("worker source path is not canonical")
        return path.toByteArray(StandardCharsets.US_ASCII)
    }

    private fun writeBytes(output: DataOutputStream, bytes: ByteArray) {
        if (bytes.size > WorkerScript.MAX_SOURCE_BYTES) throw IllegalArgumentException("worker source is too large")
        output.writeInt(bytes.size)
        output.write(bytes)
    }

    private fun readBytes(input: DataInputStream): ByteArray {
        val length = input.readInt()
        if (length !in 0..WorkerScript.MAX_SOURCE_BYTES) throw IOException("worker source length is invalid")
        return ByteArray(length).also(input::readFully)
    }

    private fun isCanonicalPath(path: String): Boolean {
        if (path.length !in 1..WorkerScript.MAX_NAME_CHARS || path.any { it.code !in 0x21..0x7e }) return false
        if (path.any { it in "\\%?#:" } || path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return false
        return try {
            InstallPaths.normalizeFilePath(path, InstallLimits()) == path
        } catch (_: InstallException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
