package dev.cem.runtime.scripting

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal sealed interface UserScriptsLoadResult {
    data object Absent : UserScriptsLoadResult

    data class Loaded(
        val scripts: List<RegisteredUserScript>,
        val worlds: List<UserScriptWorldConfiguration>,
    ) : UserScriptsLoadResult

    data class Corrupt(val reason: String) : UserScriptsLoadResult
}

/**
 * Atomic per-extension persistence for registered user scripts and world configurations.
 *
 * The registry stores the validated values, not the raw request, so reload re-runs the same
 * strict codec. The root is a platform-owned private directory, normally one per browser
 * profile. Extension identifiers are restricted before becoming file names. Writes use a
 * temporary sibling, fsync and atomic rename; symbolic links are rejected.
 *
 * Uninstalling an extension must call [delete]. Registered scripts survive extension updates by
 * design: the document is keyed by extension ID, not by an installation revision.
 */
internal class UserScriptsPersistence(
    root: Path,
    private val limits: UserScriptsLimits = UserScriptsLimits.DEFAULT,
) {
    private val root: Path = run {
        val candidate = root.toAbsolutePath().normalize()
        require(!Files.isSymbolicLink(candidate) && Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
            "userScripts persistence root must be an existing directory"
        }
        try {
            candidate.toRealPath()
        } catch (exception: IOException) {
            throw IllegalArgumentException("userScripts persistence root cannot be resolved", exception)
        }
    }

    fun load(extensionId: String): UserScriptsLoadResult {
        val file = fileFor(extensionId) ?: return UserScriptsLoadResult.Corrupt("invalid extension id")
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return UserScriptsLoadResult.Absent
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return UserScriptsLoadResult.Corrupt("persisted user scripts are not a regular file")
        }
        val size = try {
            Files.size(file)
        } catch (_: IOException) {
            return UserScriptsLoadResult.Corrupt("persisted user scripts size is unavailable")
        }
        if (size > limits.maxStateBytes) {
            return UserScriptsLoadResult.Corrupt("persisted user scripts are $size bytes; limit is ${limits.maxStateBytes}")
        }
        val bytes = try {
            Files.readAllBytes(file)
        } catch (_: IOException) {
            return UserScriptsLoadResult.Corrupt("persisted user scripts cannot be read")
        }
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            return UserScriptsLoadResult.Corrupt("persisted user scripts are not valid UTF-8")
        }
        when (val scan = dev.cem.contract.StrictJsonPreScan.scan(text, MAX_JSON_DEPTH)) {
            dev.cem.contract.JsonScanResult.Ok -> Unit
            is dev.cem.contract.JsonScanResult.Failed ->
                return UserScriptsLoadResult.Corrupt("persisted user scripts JSON rejected: ${scan.error}")
        }
        val state = try {
            JSON.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return UserScriptsLoadResult.Corrupt("persisted user scripts root must be an object")
        if (state.keys.any { it !in STATE_KEYS } || "schema" !in state) {
            return UserScriptsLoadResult.Corrupt("persisted user scripts have an unsupported schema")
        }
        if ((state["schema"] as? JsonPrimitive)?.intOrNull != SCHEMA_VERSION) {
            return UserScriptsLoadResult.Corrupt("unsupported persisted user scripts schema")
        }
        val scriptElements = when (val element = state["scripts"]) {
            null -> emptyList()
            is JsonArray -> element
            else -> return UserScriptsLoadResult.Corrupt("scripts must be an array")
        }
        if (scriptElements.size > limits.maxScriptsPerExtension) {
            return UserScriptsLoadResult.Corrupt("persisted user scripts exceed their count limit")
        }
        val scripts = ArrayList<RegisteredUserScript>(scriptElements.size)
        val ids = HashSet<String>()
        scriptElements.forEachIndexed { index, element ->
            val script = when (val parsed = UserScriptsCodec.parseRegisteredScript(element, requireId = true)) {
                is UserScriptsResult.Failure ->
                    return UserScriptsLoadResult.Corrupt("script $index rejected: ${parsed.message}")
                is UserScriptsResult.Success -> parsed.value
            }
            if (!ids.add(script.id)) return UserScriptsLoadResult.Corrupt("duplicate script id '${script.id}'")
            scripts += script
        }
        val worldElements = when (val element = state["worlds"]) {
            null -> emptyList()
            is JsonArray -> element
            else -> return UserScriptsLoadResult.Corrupt("worlds must be an array")
        }
        if (worldElements.size > limits.maxWorldConfigurations) {
            return UserScriptsLoadResult.Corrupt("persisted world configurations exceed their count limit")
        }
        val worlds = ArrayList<UserScriptWorldConfiguration>(worldElements.size)
        val worldIds = HashSet<String>()
        worldElements.forEachIndexed { index, element ->
            val world = when (val parsed = UserScriptsCodec.parseWorldConfiguration(element)) {
                is UserScriptsResult.Failure ->
                    return UserScriptsLoadResult.Corrupt("world $index rejected: ${parsed.message}")
                is UserScriptsResult.Success -> parsed.value
            }
            if (!worldIds.add(world.worldId)) {
                return UserScriptsLoadResult.Corrupt("duplicate world configuration '${world.worldId}'")
            }
            worlds += world
        }
        return UserScriptsLoadResult.Loaded(scripts, worlds)
    }

    fun save(
        extensionId: String,
        scripts: Collection<RegisteredUserScript>,
        worlds: Collection<UserScriptWorldConfiguration>,
    ) {
        val file = fileFor(extensionId) ?: throw IOException("invalid extension id")
        val document = buildJsonObject {
            put("schema", SCHEMA_VERSION)
            put(
                "scripts",
                buildJsonArray {
                    scripts.forEach { add(UserScriptsCodec.encode(it)) }
                },
            )
            put(
                "worlds",
                buildJsonArray {
                    worlds.forEach { add(UserScriptsCodec.encode(it)) }
                },
            )
        }
        val bytes = document.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > limits.maxStateBytes) {
            throw IOException("persisted user scripts are ${bytes.size} bytes; limit is ${limits.maxStateBytes}")
        }
        val temporary = Files.createTempFile(root, ".user-scripts-", ".tmp")
        try {
            FileChannel.open(
                temporary,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
                LinkOption.NOFOLLOW_LINKS,
            ).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (exception: IOException) {
            runCatching { Files.deleteIfExists(temporary) }
            throw exception
        }
    }

    fun delete(extensionId: String): Boolean {
        val file = fileFor(extensionId) ?: throw IOException("invalid extension id")
        return try {
            Files.deleteIfExists(file)
        } catch (exception: IOException) {
            throw IOException("persisted user scripts cannot be deleted", exception)
        }
    }

    private fun fileFor(extensionId: String): Path? {
        if (!EXTENSION_ID.matches(extensionId)) return null
        return root.resolve("user-scripts-$extensionId.json")
    }

    private companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_JSON_DEPTH = 32
        val EXTENSION_ID = Regex("[a-z0-9_-]{1,128}")
        val STATE_KEYS = setOf("schema", "scripts", "worlds")
        val JSON = Json {
            isLenient = false
            allowTrailingComma = false
            allowComments = false
            allowSpecialFloatingPointValues = false
        }
    }
}
