package dev.cem.runtime.storage

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** I/O, layout or corruption failure in [LocalStorage]. */
internal open class LocalStorageException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** The on-disk state is not a complete, valid storage document. */
internal class StorageCorruptionException(
    message: String,
    cause: Throwable? = null,
) : LocalStorageException(message, cause)

/** A write would exceed the partition's quota. The previous value is left untouched. */
internal class StorageQuotaExceededException(
    val requiredBytes: Long,
    val quotaBytes: Int,
) : LocalStorageException(
    "storage quota exceeded: $requiredBytes bytes required, $quotaBytes bytes allowed",
)

private val STRICT_JSON = Json {
    isLenient = false
    allowTrailingComma = false
    allowComments = false
    allowSpecialFloatingPointValues = false
}

private const val STORAGE_FILE_NAME = "storage.json"
private const val TEMP_FILE_PREFIX = ".storage-"
private const val TEMP_FILE_SUFFIX = ".tmp"
private const val FILE_OVERHEAD_BYTES = 65_536L
private const val MAX_JSON_DEPTH = 64
private const val KEY_SELECTOR_MESSAGE =
    "keys must be a string, an array of strings, an object of defaults, or null"

/** JSON number grammar. Rejects NaN, infinities, leading zeros and other non-JSON literals. */
private val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

/**
 * Lightweight, transactional `storage.local` backed by one JSON file per partition.
 *
 * ## Security and ownership model
 *
 * [root] must be an existing directory owned by the caller and used only for this storage
 * instance. This class is not a cross-process or multi-tenant isolation boundary. Callers should
 * keep one [LocalStorage] instance per root and serialize all access through it; it is
 * thread-safe for its own instances' methods, but concurrent instances on the same root are not
 * supported.
 *
 * Partition directories are derived exclusively from a trusted [StoragePartition]: a canonical
 * UUID and a validated extension id. No caller-supplied path is accepted. The root itself may not
 * be a symbolic link, and symbolic links anywhere below the root are rejected with
 * [LocalStorageException]. These checks are best-effort against a concurrent attacker on
 * platforms without an atomic no-follow primitive; the single-owner/private-directory assumption
 * is therefore part of the contract.
 *
 * Off-the-record profiles must be blocked by the dispatcher before this class is called. There is
 * no incognito partition and every value written here is persisted. Revocation is also the
 * dispatcher's responsibility: this module has no leases, so once an extension is revoked the
 * caller must stop dispatching and call [purgeExtension] to delete its data.
 *
 * ## Transaction and JSON semantics
 *
 * Every write performs a read-modify-write while holding the instance lock. The complete new
 * document is encoded as strict UTF-8, written to a temporary file in the same directory,
 * fsynced, and atomically renamed over `storage.json`. A failed quota check or serialization
 * failure never changes the current document. The quota counts the UTF-8 bytes of each raw key
 * plus the compact JSON encoding of each value (not the quoted/escaped key form), matching the
 * Chrome documentation's measurement model. This is deterministic and is also what
 * [getBytesInUse] reports.
 *
 * Values are ordinary JSON values as defined by strict parsing. `NaN`, infinities and other
 * non-JSON primitives are rejected with [IllegalArgumentException]. A [JsonNull] value is stored
 * as JSON `null`; it is distinct from an absent key.
 */
internal class LocalStorage(
    root: Path,
    private val quotaBytes: Int = QUOTA_BYTES,
) {
    private val root: Path = canonicalStorageRoot(root)
    private val lock = ReentrantLock()

    init {
        require(quotaBytes > 0) { "quotaBytes must be positive" }
    }

    /**
     * Returns the requested values. [keys] follows Chrome's `storage.local.get` selection rules:
     *
     * - `JsonNull` returns every stored item.
     * - A string returns that item if present, otherwise an empty object.
     * - An array of strings returns the present items from that selection.
     * - An object supplies defaults: present values win, missing values use the default.
     */
    fun get(partition: StoragePartition, keys: JsonElement = JsonNull): JsonObject = lock.withLock {
        val stored = load(partition)
        when (val selection = parseGetSelector(keys)) {
            is KeySelection.All -> stored
            is KeySelection.Keys -> {
                val selected = LinkedHashMap<String, JsonElement>()
                for (key in selection.keys) {
                    stored[key]?.let { selected[key] = it }
                }
                JsonObject(selected)
            }
            is KeySelection.Defaults -> {
                val selected = LinkedHashMap<String, JsonElement>()
                for ((key, default) in selection.defaults) {
                    selected[key] = stored[key] ?: default
                }
                JsonObject(selected)
            }
        }
    }

    /** Returns a point-in-time list of keys without exposing mutable storage state. */
    fun getKeys(partition: StoragePartition): List<String> = lock.withLock { load(partition).keys.toList() }

    /**
     * Returns the quota bytes used by stored items selected by [keys], or by every stored item
     * when [keys] is [JsonNull]. Defaults are never counted because they are not stored. As with
     * Chrome's API, the selection may be a string, an array of strings, or null; an object of
     * defaults is rejected.
     */
    fun getBytesInUse(partition: StoragePartition, keys: JsonElement = JsonNull): Int =
        lock.withLock {
            val stored = load(partition)
            val selection = parseStoredKeySelector(keys)
            val entries: List<Pair<String, JsonElement>> = if (selection == null) {
                stored.entries.map { (key, value) -> key to value }
            } else {
                selection.mapNotNull { key -> stored[key]?.let { key to it } }
            }

            var total = 0L
            for ((key, value) in entries) {
                total += entryBytes(key, value)
            }
            total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

    /**
     * Applies all [values] in one transaction. Returns Chrome's `onChanged` shape:
     * `{"key": {"oldValue": ..., "newValue": ...}}`. `oldValue` is omitted for new keys;
     * a key whose value is structurally unchanged is omitted from the result. If any key would
     * push the partition over quota, nothing is written and [StorageQuotaExceededException] is
     * thrown.
     */
    fun set(partition: StoragePartition, values: JsonObject): JsonObject = lock.withLock {
        if (values.isEmpty()) return@withLock JsonObject(emptyMap())
        validateJsonValue(values, "storage values")

        val stored = load(partition)
        val merged = LinkedHashMap(stored)
        val changes = LinkedHashMap<String, JsonElement>()

        for ((key, newValue) in values) {
            val oldValue = stored[key]
            if (oldValue != null && oldValue == newValue) continue

            val change = LinkedHashMap<String, JsonElement>(2)
            if (oldValue != null) change["oldValue"] = oldValue
            change["newValue"] = newValue
            changes[key] = JsonObject(change)
            merged[key] = newValue
        }

        if (changes.isEmpty()) return@withLock JsonObject(emptyMap())

        commit(partition, JsonObject(merged))
        JsonObject(changes)
    }

    /**
     * Removes the selected keys. [keys] must be a string or an array of strings (Chrome's
     * `remove` contract). Returns `{"key": {"oldValue": ...}}` for keys that existed.
     */
    fun remove(partition: StoragePartition, keys: JsonElement): JsonObject = lock.withLock {
        val keysToRemove = parseRemoveKeys(keys)
        if (keysToRemove.isEmpty()) return@withLock JsonObject(emptyMap())

        val stored = load(partition)
        val remaining = LinkedHashMap(stored)
        val changes = LinkedHashMap<String, JsonElement>()

        for (key in keysToRemove) {
            val oldValue = remaining.remove(key) ?: continue
            changes[key] = JsonObject(mapOf("oldValue" to oldValue))
        }

        if (changes.isEmpty()) return@withLock JsonObject(emptyMap())

        commit(partition, JsonObject(remaining))
        JsonObject(changes)
    }

    /**
     * Removes every value in the partition. Returns `{"key": {"oldValue": ...}}` for each item.
     */
    fun clear(partition: StoragePartition): JsonObject = lock.withLock {
        val stored = load(partition)
        if (stored.isEmpty()) return@withLock JsonObject(emptyMap())

        val changes = LinkedHashMap<String, JsonElement>()
        for ((key, oldValue) in stored) {
            changes[key] = JsonObject(mapOf("oldValue" to oldValue))
        }

        commit(partition, JsonObject(emptyMap()))
        JsonObject(changes)
    }

    /**
     * Deletes all storage data for [extensionId] in every profile below [root].
     *
     * This is uninstall/revocation cleanup and is intentionally scoped by extension id. Only
     * directories whose names are canonical UUIDs are considered, and symbolic links are never
     * followed. Other extensions and unrelated files are untouched.
     */
    fun purgeExtension(extensionId: String) {
        val directoryName = extensionDirectoryName(extensionId)
        lock.withLock {
            val profiles = try {
                Files.newDirectoryStream(root)
            } catch (exception: IOException) {
                throw LocalStorageException("cannot enumerate storage root", exception)
            }

            profiles.use { entries ->
                for (profile in entries) {
                    if (parseCanonicalUuid(profile.fileName.toString()) == null) continue
                    if (Files.isSymbolicLink(profile)) continue
                    if (!Files.isDirectory(profile, LinkOption.NOFOLLOW_LINKS)) continue

                    val extensionDirectory = profile.resolve(directoryName)
                    if (!Files.exists(extensionDirectory, LinkOption.NOFOLLOW_LINKS)) continue

                    deleteTree(extensionDirectory)
                    try {
                        Files.deleteIfExists(profile)
                    } catch (_: DirectoryNotEmptyException) {
                        // Other extensions still live in this profile directory.
                    }
                }
            }
        }
    }

    private fun commit(partition: StoragePartition, values: JsonObject) {
        val bytes = encodeStorage(values)
        val requiredBytes = totalBytes(values)
        if (requiredBytes > quotaBytes.toLong()) {
            throw StorageQuotaExceededException(requiredBytes, quotaBytes)
        }
        if (bytes.size.toLong() > maxFileBytes()) {
            throw LocalStorageException(
                "serialized storage is ${bytes.size} bytes; limit is ${maxFileBytes()}",
            )
        }

        val directory = requirePartitionDirectory(partition, create = true)
            ?: throw LocalStorageException("storage partition directory is unavailable")
        val target = directory.resolve(STORAGE_FILE_NAME)
        if (Files.isSymbolicLink(target)) {
            throw LocalStorageException(
                "$STORAGE_FILE_NAME must not be a symbolic link",
            )
        }

        val temporary = try {
            Files.createTempFile(directory, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX)
        } catch (exception: IOException) {
            throw LocalStorageException("cannot create a temporary storage file", exception)
        }

        try {
            restrictFilePermissions(temporary)
            FileChannel.open(
                temporary,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    channel.write(buffer)
                }
                channel.force(true)
            }

            try {
                Files.move(
                    temporary,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (exception: AtomicMoveNotSupportedException) {
                throw LocalStorageException(
                    "filesystem does not support atomic storage commits",
                    exception,
                )
            }
            syncDirectory(directory)
        } catch (exception: IOException) {
            if (exception is LocalStorageException) throw exception
            throw LocalStorageException("cannot commit storage", exception)
        } finally {
            try {
                Files.deleteIfExists(temporary)
            } catch (_: IOException) {
                // A leftover temporary file is ignored by all reads and overwritten later.
            }
        }
    }

    private fun encodeStorage(values: JsonObject): ByteArray {
        val text = elementText(values, "storage values")
        return try {
            strictUtf8Bytes(text)
        } catch (exception: IllegalArgumentException) {
            throw IllegalArgumentException("storage values must be valid Unicode", exception)
        }
    }

    private fun load(partition: StoragePartition): JsonObject {
        val directory = requirePartitionDirectory(partition, create = false)
            ?: return JsonObject(emptyMap())
        val file = directory.resolve(STORAGE_FILE_NAME)

        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return JsonObject(emptyMap())
        }
        if (Files.isSymbolicLink(file)) {
            throw LocalStorageException("$STORAGE_FILE_NAME must not be a symbolic link")
        }

        val attributes = try {
            Files.readAttributes(
                file,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (exception: IOException) {
            throw LocalStorageException("cannot read $STORAGE_FILE_NAME attributes", exception)
        }
        if (!attributes.isRegularFile) {
            throw StorageCorruptionException("$STORAGE_FILE_NAME must be a regular file")
        }
        if (attributes.size() > maxFileBytes()) {
            throw StorageCorruptionException(
                "$STORAGE_FILE_NAME is ${attributes.size()} bytes; limit is ${maxFileBytes()}",
            )
        }

        val bytes = readNoFollow(file)
        val text = decodeStorageUtf8(bytes)
        val element = try {
            STRICT_JSON.parseToJsonElement(text)
        } catch (exception: IllegalArgumentException) {
            throw StorageCorruptionException("$STORAGE_FILE_NAME is not valid JSON", exception)
        }
        if (element !is JsonObject) {
            throw StorageCorruptionException(
                "$STORAGE_FILE_NAME root must be a JSON object",
            )
        }
        try {
            validateJsonValue(element, "storage file")
        } catch (exception: IllegalArgumentException) {
            throw StorageCorruptionException(
                "$STORAGE_FILE_NAME contains invalid JSON values",
                exception,
            )
        }
        return element
    }

    private fun readNoFollow(path: Path): ByteArray {
        val input = try {
            Files.newInputStream(
                path,
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (exception: IOException) {
            throw LocalStorageException("cannot open $STORAGE_FILE_NAME", exception)
        } catch (exception: UnsupportedOperationException) {
            throw LocalStorageException(
                "this filesystem does not support no-follow reads",
                exception,
            )
        }

        input.use { stream ->
            val limit = maxFileBytes()
            val output = ByteArrayOutputStream(minOf(limit, 8_192L).toInt())
            val buffer = ByteArray(8_192)
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > limit) {
                    throw StorageCorruptionException(
                        "$STORAGE_FILE_NAME exceeds the $limit byte limit",
                    )
                }
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }

    /**
     * Resolves a partition directory without following symbolic links. Returns `null` if
     * [create] is false and either directory component does not exist.
     */
    private fun requirePartitionDirectory(
        partition: StoragePartition,
        create: Boolean,
    ): Path? {
        var current = root
        val components = arrayOf(partition.profileId.toString(), partition.directoryName)

        for (component in components) {
            val next = current.resolve(component)
            if (!Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                if (!create) return null
                try {
                    Files.createDirectory(next)
                } catch (exception: FileAlreadyExistsException) {
                    // Re-check below; a concurrent creator may have introduced a link.
                } catch (exception: IOException) {
                    throw LocalStorageException(
                        "cannot create storage partition directory",
                        exception,
                    )
                }
            }

            if (Files.isSymbolicLink(next)) {
                throw LocalStorageException(
                    "symbolic links are not allowed below the storage root",
                )
            }
            if (!Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                throw LocalStorageException(
                    "storage partition path component must be a directory",
                )
            }
            current = next
        }
        return current
    }

    private fun parseGetSelector(keys: JsonElement): KeySelection = when (keys) {
        JsonNull -> KeySelection.All
        is JsonPrimitive -> {
            require(keys.isString) { KEY_SELECTOR_MESSAGE }
            requireValidTextKey(keys.content)
            KeySelection.Keys(listOf(keys.content))
        }
        is JsonArray -> KeySelection.Keys(parseKeyArray(keys))
        is JsonObject -> {
            for (key in keys.keys) {
                requireValidTextKey(key)
            }
            elementText(keys, "storage defaults")
            KeySelection.Defaults(keys)
        }
    }

    /** Returns null for "all stored items". Rejects the defaults-object form. */
    private fun parseStoredKeySelector(keys: JsonElement): List<String>? = when (keys) {
        JsonNull -> null
        is JsonPrimitive -> {
            require(keys.isString) { KEY_SELECTOR_MESSAGE }
            requireValidTextKey(keys.content)
            listOf(keys.content)
        }
        is JsonArray -> parseKeyArray(keys)
        else -> throw IllegalArgumentException(KEY_SELECTOR_MESSAGE)
    }

    private fun parseRemoveKeys(keys: JsonElement): List<String> = when (keys) {
        is JsonPrimitive -> {
            require(keys.isString) {
                "keys must be a string or an array of strings"
            }
            requireValidTextKey(keys.content)
            listOf(keys.content)
        }
        is JsonArray -> parseKeyArray(keys)
        else -> throw IllegalArgumentException(
            "keys must be a string or an array of strings",
        )
    }

    private fun parseKeyArray(array: JsonArray): List<String> {
        val keys = LinkedHashSet<String>()
        for ((index, element) in array.withIndex()) {
            require(element is JsonPrimitive && element.isString) {
                "keys[$index] must be a string"
            }
            requireValidTextKey(element.content)
            keys += element.content
        }
        return keys.toList()
    }

    private fun requireValidTextKey(key: String) {
        try {
            strictUtf8Bytes(key)
        } catch (exception: IllegalArgumentException) {
            throw IllegalArgumentException("storage key is not valid Unicode", exception)
        }
    }

    private fun totalBytes(values: JsonObject): Long {
        var total = 0L
        for ((key, value) in values) {
            total += entryBytes(key, value)
        }
        return total
    }

    /**
     * Deterministic per-entry size: the UTF-8 bytes of the raw key plus the compact, key-sorted
     * JSON encoding of the value. This follows Chrome's documentation model (key length plus the
     * value's JSON string) rather than counting JSON quotes or escapes around the key.
     */
    private fun entryBytes(key: String, value: JsonElement): Long =
        key.toByteArray(Charsets.UTF_8).size.toLong() +
            canonicalJson(value).toString().toByteArray(Charsets.UTF_8).size.toLong()

    private fun canonicalJson(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> {
            val sorted = LinkedHashMap<String, JsonElement>()
            for ((key, value) in element.entries.sortedBy { it.key }) {
                sorted[key] = canonicalJson(value)
            }
            JsonObject(sorted)
        }
        is JsonArray -> JsonArray(element.map(::canonicalJson))
        else -> element
    }

    private fun elementText(element: JsonElement, what: String): String {
        validateJsonValue(element, what)
        val text = try {
            element.toString()
        } catch (exception: RuntimeException) {
            throw IllegalArgumentException("$what must be ordinary JSON", exception)
        }
        try {
            strictUtf8Bytes(text)
        } catch (exception: IllegalArgumentException) {
            throw IllegalArgumentException("$what must be valid Unicode", exception)
        }

        val reparsed = try {
            STRICT_JSON.parseToJsonElement(text)
        } catch (exception: IllegalArgumentException) {
            throw IllegalArgumentException("$what must be ordinary JSON", exception)
        }
        require(reparsed == element) { "$what must be ordinary JSON" }
        return text
    }

    /**
     * The kotlinx tree parser accepts some non-JSON literals (for example `NaN`) even when special
     * floating point values are disabled. Validate the tree explicitly so only JSON values reach
     * the file.
     */
    private fun validateJsonValue(
        element: JsonElement,
        what: String,
        depth: Int = 1,
    ) {
        require(depth <= MAX_JSON_DEPTH) {
            "$what exceeds the maximum JSON depth of $MAX_JSON_DEPTH"
        }
        when (element) {
            is JsonNull -> Unit
            is JsonObject -> {
                for ((key, value) in element) {
                    requireValidTextKey(key)
                    validateJsonValue(value, what, depth + 1)
                }
            }
            is JsonArray -> element.forEach {
                validateJsonValue(it, what, depth + 1)
            }
            is JsonPrimitive -> {
                if (element.isString) return
                require(
                    JSON_NUMBER.matches(element.content) ||
                        element.content == "true" ||
                        element.content == "false",
                ) { "$what must be ordinary JSON" }
            }
        }
    }

    private fun strictUtf8Bytes(text: String): ByteArray {
        val encoder = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            val encoded = encoder.encode(java.nio.CharBuffer.wrap(text))
            ByteArray(encoded.remaining()).also { encoded.get(it) }
        } catch (exception: CharacterCodingException) {
            throw IllegalArgumentException("text is not valid Unicode", exception)
        }
    }

    private fun decodeStorageUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (exception: CharacterCodingException) {
        throw StorageCorruptionException("$STORAGE_FILE_NAME is not valid UTF-8", exception)
    }

    private fun maxFileBytes(): Long = quotaBytes.toLong() * 4L + FILE_OVERHEAD_BYTES

    private fun restrictFilePermissions(path: Path) {
        try {
            Files.setPosixFilePermissions(
                path,
                PosixFilePermissions.fromString("rw-------"),
            )
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem; the private root is the caller's responsibility.
        } catch (_: IOException) {
            // Best-effort hardening only.
        }
    }

    private fun syncDirectory(directory: Path) {
        try {
            FileChannel.open(directory, StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
        } catch (_: IOException) {
            // Windows and some filesystems do not allow opening a directory as a channel.
        } catch (_: UnsupportedOperationException) {
            // Durability of the rename is best-effort where directory fsync is unavailable.
        }
    }

    private fun deleteTree(path: Path) {
        try {
            Files.walkFileTree(
                path,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(
                        file: Path,
                        attributes: BasicFileAttributes,
                    ): FileVisitResult {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(
                        directory: Path,
                        exception: IOException?,
                    ): FileVisitResult {
                        if (exception != null) throw exception
                        Files.deleteIfExists(directory)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        } catch (exception: IOException) {
            throw LocalStorageException("cannot delete storage data", exception)
        }
    }

    private sealed interface KeySelection {
        data object All : KeySelection
        data class Keys(val keys: List<String>) : KeySelection
        data class Defaults(val defaults: JsonObject) : KeySelection
    }

    companion object {
        /** Chrome MV3's `storage.local.QUOTA_BYTES`. */
        const val QUOTA_BYTES: Int = 10 * 1024 * 1024
    }
}

private fun canonicalStorageRoot(root: Path): Path {
    val absolute = root.toAbsolutePath().normalize()
    if (Files.isSymbolicLink(absolute)) {
        throw LocalStorageException("storage root must not be a symbolic link")
    }

    val real = try {
        absolute.toRealPath()
    } catch (exception: IOException) {
        throw LocalStorageException("storage root does not exist", exception)
    }
    if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
        throw LocalStorageException("storage root must be a directory")
    }
    return real
}

private fun parseCanonicalUuid(value: String): UUID? {
    val uuid = try {
        UUID.fromString(value)
    } catch (_: IllegalArgumentException) {
        return null
    }
    return uuid.takeIf { it.toString() == value }
}
