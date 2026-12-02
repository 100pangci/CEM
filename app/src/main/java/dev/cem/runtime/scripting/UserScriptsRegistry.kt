package dev.cem.runtime.scripting

import dev.cem.contract.InstallationRef
import java.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray

/**
 * Persistent, permission-gated registry for the `chrome.userScripts` control surface.
 *
 * The registry implements the stateful methods that do not require a browser execution host:
 * `register`, `update`, `unregister`, `getScripts`, `configureWorld`,
 * `getWorldConfigurations` and `resetWorldConfiguration`. `execute` is intentionally absent:
 * CEM has no verified Host path that can inject a script into a normal tab, and returning a
 * synthetic result would violate the no-fake-host contract.
 *
 * [access] is consulted before every operation and is expected to read the live install owner
 * and Permission Manager. Returning null, a disabled extension or a set without the granted
 * `userScripts` permission rejects the call. Nothing in the persisted document grants access.
 *
 * The registry is keyed by extension ID so registered scripts survive extension updates.
 * Uninstall must call [purge]; a corrupt document fails closed instead of being partially used.
 */
internal class UserScriptsRegistry(
    private val persistence: UserScriptsPersistence,
    private val access: (String) -> UserScriptsAccess?,
    private val limits: UserScriptsLimits = UserScriptsLimits.DEFAULT,
) {
    private val lock = Any()
    private val states = LinkedHashMap<String, ActiveUserScripts>()

    fun register(extensionId: String, scripts: JsonArray): UserScriptsResult<List<RegisteredUserScript>> =
        synchronized(lock) {
            val state = when (val authorized = authorizedState(extensionId)) {
                is UserScriptsResult.Failure -> return authorized
                is UserScriptsResult.Success -> authorized.value
            }
            if (state.scripts.size + scripts.size > limits.maxScriptsPerExtension) {
                return UserScriptsResult.Failure(
                    UserScriptsError.LIMIT_EXCEEDED,
                    "extension would have ${state.scripts.size + scripts.size} scripts; " +
                        "limit is ${limits.maxScriptsPerExtension}",
                )
            }
            val parsed = ArrayList<RegisteredUserScript>(scripts.size)
            val batchIds = HashSet<String>()
            scripts.forEachIndexed { index, element ->
                val script = when (val result = UserScriptsCodec.parseRegisteredScript(element, limits, requireId = false)) {
                    is UserScriptsResult.Failure ->
                        return UserScriptsResult.Failure(result.error, result.message, relocate(result.path, index))
                    is UserScriptsResult.Success -> result.value
                }
                val id = if (batchIds.contains(script.id) || script.id in state.scripts) {
                    return UserScriptsResult.Failure(
                        UserScriptsError.DUPLICATE_ID,
                        "script id '${script.id}' already exists",
                        "\$[$index].id",
                    )
                } else {
                    script.id
                }
                if (!batchIds.add(id)) return UserScriptsResult.Failure(UserScriptsError.DUPLICATE_ID, "duplicate id")
                parsed += script
            }

            val previous = LinkedHashMap(state.scripts)
            parsed.forEach { state.scripts[it.id] = it }
            if (!persist(extensionId, state)) {
                state.scripts.clear()
                state.scripts.putAll(previous)
                return UserScriptsResult.Failure(UserScriptsError.STORAGE_ERROR, "user scripts could not be persisted")
            }
            UserScriptsResult.Success(parsed)
        }

    fun update(extensionId: String, scripts: JsonArray): UserScriptsResult<List<RegisteredUserScript>> =
        synchronized(lock) {
            val state = when (val authorized = authorizedState(extensionId)) {
                is UserScriptsResult.Failure -> return authorized
                is UserScriptsResult.Success -> authorized.value
            }
            val parsed = ArrayList<RegisteredUserScript>(scripts.size)
            val ids = HashSet<String>()
            scripts.forEachIndexed { index, element ->
                val script = when (val result = UserScriptsCodec.parseRegisteredScript(element, limits, requireId = true)) {
                    is UserScriptsResult.Failure ->
                        return UserScriptsResult.Failure(result.error, result.message, relocate(result.path, index))
                    is UserScriptsResult.Success -> result.value
                }
                if (!ids.add(script.id)) {
                    return UserScriptsResult.Failure(
                        UserScriptsError.DUPLICATE_ID,
                        "duplicate script id '${script.id}' in update",
                        "\$[$index].id",
                    )
                }
                if (script.id !in state.scripts) {
                    return UserScriptsResult.Failure(
                        UserScriptsError.NOT_FOUND,
                        "script '${script.id}' is not registered",
                        "\$[$index].id",
                    )
                }
                parsed += script
            }
            val previous = LinkedHashMap(state.scripts)
            parsed.forEach { state.scripts[it.id] = it }
            if (!persist(extensionId, state)) {
                state.scripts.clear()
                state.scripts.putAll(previous)
                return UserScriptsResult.Failure(UserScriptsError.STORAGE_ERROR, "user scripts could not be persisted")
            }
            UserScriptsResult.Success(parsed)
        }

    fun unregister(extensionId: String, ids: Set<String>? = null): UserScriptsResult<Unit> = synchronized(lock) {
        val state = when (val authorized = authorizedState(extensionId)) {
            is UserScriptsResult.Failure -> return authorized
            is UserScriptsResult.Success -> authorized.value
        }
        val previous = LinkedHashMap(state.scripts)
        if (ids == null) {
            state.scripts.clear()
        } else {
            ids.forEach(state.scripts::remove)
        }
        if (previous.size == state.scripts.size) return UserScriptsResult.Success(Unit)
        if (!persist(extensionId, state)) {
            state.scripts.clear()
            state.scripts.putAll(previous)
            return UserScriptsResult.Failure(UserScriptsError.STORAGE_ERROR, "user scripts could not be persisted")
        }
        UserScriptsResult.Success(Unit)
    }

    fun getScripts(extensionId: String, ids: Set<String>? = null): UserScriptsResult<List<RegisteredUserScript>> =
        synchronized(lock) {
            val state = when (val authorized = authorizedState(extensionId)) {
                is UserScriptsResult.Failure -> return authorized
                is UserScriptsResult.Success -> authorized.value
            }
            val selected = if (ids == null) {
                state.scripts.values.toList()
            } else {
                state.scripts.values.filter { it.id in ids }
            }
            UserScriptsResult.Success(selected)
        }

    fun getScriptsJson(extensionId: String, ids: Set<String>? = null): UserScriptsResult<JsonArray> =
        when (val result = getScripts(extensionId, ids)) {
            is UserScriptsResult.Failure -> result
            is UserScriptsResult.Success -> UserScriptsResult.Success(
                buildJsonArray { result.value.forEach { add(UserScriptsCodec.encode(it)) } },
            )
        }

    fun configureWorld(extensionId: String, properties: JsonObject): UserScriptsResult<UserScriptWorldConfiguration> =
        synchronized(lock) {
            val state = when (val authorized = authorizedState(extensionId)) {
                is UserScriptsResult.Failure -> return authorized
                is UserScriptsResult.Success -> authorized.value
            }
            val config = when (val parsed = UserScriptsCodec.parseWorldConfiguration(properties, limits)) {
                is UserScriptsResult.Failure -> return parsed
                is UserScriptsResult.Success -> parsed.value
            }
            if (config.worldId !in state.worlds && state.worlds.size >= limits.maxWorldConfigurations) {
                return UserScriptsResult.Failure(
                    UserScriptsError.LIMIT_EXCEEDED,
                    "world configuration limit is ${limits.maxWorldConfigurations}",
                )
            }
            val previous = state.worlds[config.worldId]
            state.worlds[config.worldId] = config
            if (!persist(extensionId, state)) {
                if (previous == null) state.worlds.remove(config.worldId) else state.worlds[config.worldId] = previous
                return UserScriptsResult.Failure(UserScriptsError.STORAGE_ERROR, "world configuration could not be persisted")
            }
            UserScriptsResult.Success(config)
        }

    fun getWorldConfigurations(extensionId: String): UserScriptsResult<List<UserScriptWorldConfiguration>> =
        synchronized(lock) {
            val state = when (val authorized = authorizedState(extensionId)) {
                is UserScriptsResult.Failure -> return authorized
                is UserScriptsResult.Success -> authorized.value
            }
            UserScriptsResult.Success(state.worlds.values.toList())
        }

    fun getWorldConfigurationsJson(extensionId: String): UserScriptsResult<JsonArray> =
        when (val result = getWorldConfigurations(extensionId)) {
            is UserScriptsResult.Failure -> result
            is UserScriptsResult.Success -> UserScriptsResult.Success(
                buildJsonArray { result.value.forEach { add(UserScriptsCodec.encode(it)) } },
            )
        }

    fun resetWorldConfiguration(extensionId: String, worldId: String? = null): UserScriptsResult<Unit> =
        synchronized(lock) {
            val state = when (val authorized = authorizedState(extensionId)) {
                is UserScriptsResult.Failure -> return authorized
                is UserScriptsResult.Success -> authorized.value
            }
            val target = worldId ?: UserScriptWorlds.USER_SCRIPT
            if (target.isEmpty() || target.length > limits.maxWorldIdChars || target.any { it.isISOControl() }) {
                return UserScriptsResult.Failure(UserScriptsError.INVALID_ARGUMENT, "invalid worldId", "\$")
            }
            val previous = state.worlds.remove(target)
                ?: return UserScriptsResult.Success(Unit)
            if (!persist(extensionId, state)) {
                state.worlds[target] = previous
                return UserScriptsResult.Failure(UserScriptsError.STORAGE_ERROR, "world configuration could not be persisted")
            }
            UserScriptsResult.Success(Unit)
        }

    /** Removes all in-memory and persisted state for an uninstalled extension. */
    fun purge(extensionId: String): UserScriptsResult<Unit> = synchronized(lock) {
        states.remove(extensionId)
        return try {
            persistence.delete(extensionId)
            UserScriptsResult.Success(Unit)
        } catch (_: IOException) {
            UserScriptsResult.Failure(UserScriptsError.STORAGE_ERROR, "user scripts could not be deleted")
        }
    }

    fun close() = synchronized(lock) { states.clear() }

    private fun authorizedState(extensionId: String): UserScriptsResult<ActiveUserScripts> {
        val authority = try {
            access(extensionId)
        } catch (_: Exception) {
            null
        } ?: return UserScriptsResult.Failure(UserScriptsError.UNAUTHORIZED, "no live authorization for this extension")
        if (!authority.enabled || !authority.hasPermission) {
            return UserScriptsResult.Failure(UserScriptsError.PERMISSION_DENIED, "userScripts is not granted")
        }
        val existing = states[extensionId]
        if (existing != null) {
            // Updates rotate the installation identity but keep registered user scripts.
            existing.installation = authority.installation
            return UserScriptsResult.Success(existing)
        }
        val loaded = when (val persisted = persistence.load(extensionId)) {
            UserScriptsLoadResult.Absent -> ActiveUserScripts(
                authority.installation,
                LinkedHashMap(),
                LinkedHashMap(),
            )
            is UserScriptsLoadResult.Corrupt ->
                return UserScriptsResult.Failure(UserScriptsError.CORRUPT_STATE, persisted.reason)
            is UserScriptsLoadResult.Loaded -> ActiveUserScripts(
                authority.installation,
                persisted.scripts.associateByTo(LinkedHashMap()) { it.id },
                persisted.worlds.associateByTo(LinkedHashMap()) { it.worldId },
            )
        }
        states[extensionId] = loaded
        return UserScriptsResult.Success(loaded)
    }

    private fun persist(extensionId: String, state: ActiveUserScripts): Boolean = try {
        persistence.save(extensionId, state.scripts.values, state.worlds.values)
        true
    } catch (_: IOException) {
        false
    }

    private fun relocate(path: String?, index: Int): String = when {
        path == null || path == "$" -> "\$[$index]"
        path.startsWith("$.") -> "\$[$index]" + path.removePrefix("$")
        else -> "\$[$index]"
    }

    private class ActiveUserScripts(
        var installation: InstallationRef,
        val scripts: LinkedHashMap<String, RegisteredUserScript>,
        val worlds: LinkedHashMap<String, UserScriptWorldConfiguration>,
    )
}
