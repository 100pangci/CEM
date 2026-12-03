package dev.cem.runtime.storage

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** Storage areas implemented by CEM. `sync` and `managed` are intentionally absent. */
internal enum class StorageArea(val wireName: String) {
    LOCAL("local"),
    SESSION("session");

    companion object {
        fun fromWireName(value: String): StorageArea? = entries.firstOrNull { it.wireName == value }
    }
}

/** Chrome's `storage.AccessLevel` values. */
internal enum class StorageAccessLevel(val wireName: String) {
    TRUSTED_CONTEXTS("TRUSTED_CONTEXTS"),
    TRUSTED_AND_UNTRUSTED_CONTEXTS("TRUSTED_AND_UNTRUSTED_CONTEXTS");

    companion object {
        fun fromWireName(value: String): StorageAccessLevel? =
            entries.firstOrNull { it.wireName == value }
    }
}

/** Raised before any data operation when the caller's context is not allowed in this area. */
internal class StorageAccessDeniedException(val area: StorageArea) :
    IllegalStateException("the ${area.wireName} storage area is not accessible from this context")

/**
 * Single facade over the persistent `local` area and the process-local `session` area.
 *
 * Access levels follow Chrome: `local` defaults to `TRUSTED_AND_UNTRUSTED_CONTEXTS`, while
 * `session` defaults to `TRUSTED_CONTEXTS`. Only `session` currently exposes `setAccessLevel`;
 * restricting `local` would have to persist across runtime restarts, which CEM does not yet do,
 * so callers must not claim that behavior.
 */
internal class StorageService(
    private val local: LocalStorage,
    private val session: SessionStorage = SessionStorage(),
) {
    private data class AccessKey(val area: StorageArea, val partition: StoragePartition)

    private val accessLock = Any()
    private val accessLevels = HashMap<AccessKey, StorageAccessLevel>()

    fun defaultAccessLevel(area: StorageArea): StorageAccessLevel = when (area) {
        StorageArea.LOCAL -> StorageAccessLevel.TRUSTED_AND_UNTRUSTED_CONTEXTS
        StorageArea.SESSION -> StorageAccessLevel.TRUSTED_CONTEXTS
    }

    fun accessLevel(area: StorageArea, partition: StoragePartition): StorageAccessLevel =
        synchronized(accessLock) {
            accessLevels[AccessKey(area, partition)] ?: defaultAccessLevel(area)
        }

    fun allows(area: StorageArea, partition: StoragePartition, trustedContext: Boolean): Boolean {
        if (trustedContext) return true
        return accessLevel(area, partition) == StorageAccessLevel.TRUSTED_AND_UNTRUSTED_CONTEXTS
    }

    fun requireAccess(area: StorageArea, partition: StoragePartition, trustedContext: Boolean) {
        if (!allows(area, partition, trustedContext)) throw StorageAccessDeniedException(area)
    }

    /**
     * Chrome exposes this for every area, but CEM only registers the `session` form. Never accept
     * a `local` restriction that would silently disappear on the next runtime restart.
     */
    fun setAccessLevel(
        area: StorageArea,
        partition: StoragePartition,
        level: StorageAccessLevel,
    ) {
        require(area == StorageArea.SESSION) {
            "setAccessLevel is only backed for storage.session"
        }
        synchronized(accessLock) {
            val key = AccessKey(area, partition)
            if (level == defaultAccessLevel(area)) accessLevels.remove(key)
            else accessLevels[key] = level
        }
    }

    fun get(area: StorageArea, partition: StoragePartition, keys: JsonElement = JsonNull): JsonObject =
        when (area) {
            StorageArea.LOCAL -> local.get(partition, keys)
            StorageArea.SESSION -> session.get(partition, keys)
        }

    fun getKeys(area: StorageArea, partition: StoragePartition): List<String> = when (area) {
        StorageArea.LOCAL -> local.getKeys(partition)
        StorageArea.SESSION -> session.getKeys(partition)
    }

    fun getBytesInUse(
        area: StorageArea,
        partition: StoragePartition,
        keys: JsonElement = JsonNull,
    ): Int = when (area) {
        StorageArea.LOCAL -> local.getBytesInUse(partition, keys)
        StorageArea.SESSION -> session.getBytesInUse(partition, keys)
    }

    fun set(area: StorageArea, partition: StoragePartition, values: JsonObject): JsonObject =
        when (area) {
            StorageArea.LOCAL -> local.set(partition, values)
            StorageArea.SESSION -> session.set(partition, values)
        }

    fun remove(area: StorageArea, partition: StoragePartition, keys: JsonElement): JsonObject =
        when (area) {
            StorageArea.LOCAL -> local.remove(partition, keys)
            StorageArea.SESSION -> session.remove(partition, keys)
        }

    fun clear(area: StorageArea, partition: StoragePartition): JsonObject = when (area) {
        StorageArea.LOCAL -> local.clear(partition)
        StorageArea.SESSION -> session.clear(partition)
    }

    /** Uninstall cleanup: persistent files and process-local values for the extension. */
    fun purgeExtension(extensionId: String) {
        local.purgeExtension(extensionId)
        clearExtensionSession(extensionId)
    }

    /** Extension reload/disable clears session data without touching persistent local data. */
    fun clearExtensionSession(extensionId: String) {
        session.purgeExtension(extensionId)
        synchronized(accessLock) {
            accessLevels.keys.removeAll { it.partition.extensionId == extensionId }
        }
    }

    /** Runtime/session shutdown: drop all session values and their access levels. */
    fun clearSessionData() {
        session.clearAll()
        synchronized(accessLock) {
            accessLevels.keys.removeAll { it.area == StorageArea.SESSION }
        }
    }
}
