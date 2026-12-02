package dev.cem.runtime.storage

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * In-memory `storage.session` for one CEM process.
 *
 * Data is scoped by [StoragePartition] and survives document, endpoint and worker churn inside
 * the same runtime, exactly like Chrome's session area survives service-worker restarts. It is
 * deliberately not written to disk: [clearAll] (and therefore a browser/runtime restart) drops it.
 *
 * The dispatcher owns retention, access level and revocation policy. This class only implements
 * the storage-area data semantics and the same quota/change model as [LocalStorage].
 */
internal class SessionStorage(
    private val quotaBytes: Int = QUOTA_BYTES,
) {
    private val lock = ReentrantLock()
    private val partitions = HashMap<StoragePartition, JsonObject>()

    init {
        require(quotaBytes > 0) { "quotaBytes must be positive" }
    }

    fun get(partition: StoragePartition, keys: JsonElement = JsonNull): JsonObject = lock.withLock {
        selectStorageValues(load(partition), keys)
    }

    fun getKeys(partition: StoragePartition): List<String> = lock.withLock {
        load(partition).keys.toList()
    }

    fun getBytesInUse(partition: StoragePartition, keys: JsonElement = JsonNull): Int =
        lock.withLock {
            val stored = load(partition)
            val selection = parseStorageStoredKeySelector(keys)
            val entries: List<Pair<String, JsonElement>> = if (selection == null) {
                stored.entries.map { (key, value) -> key to value }
            } else {
                selection.mapNotNull { key -> stored[key]?.let { key to it } }
            }

            var total = 0L
            for ((key, value) in entries) {
                total += storageEntryBytes(key, value)
            }
            total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

    fun set(partition: StoragePartition, values: JsonObject): JsonObject = lock.withLock {
        if (values.isEmpty()) return@withLock JsonObject(emptyMap())
        validateStorageJsonValue(values, "storage values")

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

        val updated = JsonObject(merged)
        // Verify serializability as well as the quota; session values are never persisted, but the
        // accepted value set and byte accounting must match storage.local exactly.
        requireStorageElementText(updated, "storage values")
        val requiredBytes = storageTotalBytes(updated)
        if (requiredBytes > quotaBytes.toLong()) {
            throw StorageQuotaExceededException(requiredBytes, quotaBytes)
        }

        partitions[partition] = updated
        JsonObject(changes)
    }

    fun remove(partition: StoragePartition, keys: JsonElement): JsonObject = lock.withLock {
        val keysToRemove = parseStorageRemoveKeys(keys)
        if (keysToRemove.isEmpty()) return@withLock JsonObject(emptyMap())

        val stored = load(partition)
        val remaining = LinkedHashMap(stored)
        val changes = LinkedHashMap<String, JsonElement>()

        for (key in keysToRemove) {
            val oldValue = remaining.remove(key) ?: continue
            changes[key] = JsonObject(mapOf("oldValue" to oldValue))
        }

        if (changes.isEmpty()) return@withLock JsonObject(emptyMap())

        if (remaining.isEmpty()) {
            partitions.remove(partition)
        } else {
            partitions[partition] = JsonObject(remaining)
        }
        JsonObject(changes)
    }

    fun clear(partition: StoragePartition): JsonObject = lock.withLock {
        val stored = load(partition)
        if (stored.isEmpty()) return@withLock JsonObject(emptyMap())

        val changes = LinkedHashMap<String, JsonElement>()
        for ((key, oldValue) in stored) {
            changes[key] = JsonObject(mapOf("oldValue" to oldValue))
        }

        partitions.remove(partition)
        JsonObject(changes)
    }

    /** Session data is process-local, so uninstall cleanup only needs to forget the extension. */
    fun purgeExtension(extensionId: String) {
        lock.withLock {
            partitions.keys.removeAll { it.extensionId == extensionId }
        }
    }

    /** Drops every session partition, for example when the owning runtime closes. */
    fun clearAll() {
        lock.withLock { partitions.clear() }
    }

    private fun load(partition: StoragePartition): JsonObject =
        partitions[partition] ?: JsonObject(emptyMap())

    companion object {
        /** Chrome's `storage.session.QUOTA_BYTES`. */
        const val QUOTA_BYTES: Int = 10 * 1024 * 1024
    }
}
