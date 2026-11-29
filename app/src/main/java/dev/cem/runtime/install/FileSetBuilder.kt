package dev.cem.runtime.install

/**
 * Accumulates a flat file set while rejecting duplicates, file/directory
 * conflicts and bounded-resource overflows.
 *
 * A payload is represented as one sealed snapshot, so a "directory" is only an
 * implied alias. Rejecting conflicts keeps `readText` and future resource
 * lookups unambiguous.
 */
internal class FileSetBuilder(
    private val limits: InstallLimits,
) {
    private val files = LinkedHashMap<String, ByteArray>()
    private val directories = HashSet<String>()
    private var totalBytes: Long = 0L

    val entryCount: Int
        get() = files.size + directories.size

    fun contains(path: String): Boolean = files.containsKey(path)

    fun addDirectory(path: String) {
        val segments = path.split('/')
        val current = StringBuilder(path.length)
        for (segment in segments) {
            if (current.isNotEmpty()) current.append('/')
            current.append(segment)
            val candidate = current.toString()
            if (files.containsKey(candidate)) {
                throw InstallException(
                    InstallFailure.PATH_CONFLICT,
                    "path '$candidate' is used as both a file and a directory",
                )
            }
            directories.add(candidate)
        }
        checkEntryCount()
    }

    fun addFile(path: String, bytes: ByteArray) {
        if (files.containsKey(path)) {
            throw InstallException(
                InstallFailure.DUPLICATE_PATH,
                "duplicate file path '$path'",
            )
        }
        if (directories.contains(path)) {
            throw InstallException(
                InstallFailure.PATH_CONFLICT,
                "path '$path' is used as both a file and a directory",
            )
        }
        var ancestorEnd = path.indexOf('/')
        while (ancestorEnd >= 0) {
            val ancestor = path.substring(0, ancestorEnd)
            if (files.containsKey(ancestor)) {
                throw InstallException(
                    InstallFailure.PATH_CONFLICT,
                    "file '$ancestor' is also used as a directory",
                )
            }
            directories.add(ancestor)
            ancestorEnd = path.indexOf('/', ancestorEnd + 1)
        }
        if (bytes.size.toLong() > limits.maxEntryBytes) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "file '$path' exceeds the ${limits.maxEntryBytes} byte limit",
            )
        }
        totalBytes += bytes.size.toLong()
        if (totalBytes > limits.maxTotalBytes) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "payload exceeds the ${limits.maxTotalBytes} byte limit",
            )
        }
        files[path] = bytes
        checkEntryCount()
    }

    fun build(): Map<String, ByteArray> =
        java.util.Collections.unmodifiableMap(LinkedHashMap(files))

    private fun checkEntryCount() {
        if (entryCount > limits.maxEntries) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "payload exceeds the ${limits.maxEntries} entry limit",
            )
        }
    }
}
