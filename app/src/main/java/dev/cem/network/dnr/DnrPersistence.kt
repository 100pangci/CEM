package dev.cem.network.dnr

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
import kotlinx.serialization.json.putJsonObject

internal sealed interface DnrPersistedLoad {
    data object Absent : DnrPersistedLoad

    data class Loaded(val state: DnrPersistedState) : DnrPersistedLoad

    data class Corrupt(val reason: String) : DnrPersistedLoad
}

/**
 * Per-extension persistent metadata for declarativeNetRequest.
 *
 * Only dynamic rules and the user-visible static ruleset selection are persisted. Session rules
 * intentionally live in memory and disappear when the service instance goes away, mirroring
 * Chrome's browser-session lifetime. Ruleset contents are stored as the validated JSON that the
 * extension submitted, so reload re-runs exactly the same strict parser instead of trusting a
 * second CEM-specific serialization.
 */
internal data class DnrPersistedState(
    val dynamicRules: JsonArray = JsonArray(emptyList()),
    /** Null means "use the manifest defaults". */
    val enabledRulesetIds: Set<String>? = null,
    val disabledStaticRules: Map<String, Set<Int>> = emptyMap(),
)

/**
 * Atomic JSON-file persistence for [DnrPersistedState].
 *
 * The root is a single-owner private directory supplied by the platform (one per browser
 * profile). Extension identifiers become file names only after passing a strict character
 * grammar; no other caller-supplied path is used. Every write goes to a temporary sibling,
 * is fsynced and renamed atomically. Symbolic links are rejected.
 */
internal class DnrPersistence(
    root: Path,
    private val staticLimits: DnrStaticLimits = DnrStaticLimits.DEFAULT,
) {
    private val root: Path = run {
        val candidate = root.toAbsolutePath().normalize()
        require(!Files.isSymbolicLink(candidate) && Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
            "declarativeNetRequest persistence root must be an existing directory"
        }
        try {
            candidate.toRealPath()
        } catch (exception: IOException) {
            throw IllegalArgumentException("declarativeNetRequest persistence root cannot be resolved", exception)
        }
    }

    fun load(extensionId: String): DnrPersistedLoad {
        val file = fileFor(extensionId) ?: return DnrPersistedLoad.Corrupt("invalid extension id")
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return DnrPersistedLoad.Absent
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return DnrPersistedLoad.Corrupt("persisted state is not a regular file")
        }
        val size = try {
            Files.size(file)
        } catch (exception: IOException) {
            return DnrPersistedLoad.Corrupt("persisted state size is unavailable")
        }
        if (size > staticLimits.maxPersistedStateBytes) {
            return DnrPersistedLoad.Corrupt("persisted state is $size bytes; limit is ${staticLimits.maxPersistedStateBytes}")
        }
        val bytes = try {
            Files.readAllBytes(file)
        } catch (exception: IOException) {
            return DnrPersistedLoad.Corrupt("persisted state cannot be read")
        }
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            return DnrPersistedLoad.Corrupt("persisted state is not valid UTF-8")
        }
        when (val scan = dev.cem.contract.StrictJsonPreScan.scan(text, MAX_JSON_DEPTH)) {
            dev.cem.contract.JsonScanResult.Ok -> Unit
            is dev.cem.contract.JsonScanResult.Failed ->
                return DnrPersistedLoad.Corrupt("persisted state JSON rejected: ${scan.error}")
        }
        val root = try {
            JSON.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return DnrPersistedLoad.Corrupt("persisted state root must be a JSON object")

        if (root.keys.any { it !in STATE_KEYS } || "schema" !in root || "dynamicRules" !in root) {
            return DnrPersistedLoad.Corrupt("persisted state has an unsupported schema")
        }
        val schema = (root["schema"] as? JsonPrimitive)?.intOrNull
        if (schema != SCHEMA_VERSION) {
            return DnrPersistedLoad.Corrupt("unsupported persisted state schema")
        }
        val dynamicRules = root["dynamicRules"] as? JsonArray
            ?: return DnrPersistedLoad.Corrupt("dynamicRules must be an array")
        val enabledElement = root["enabledRulesetIds"]
        val enabled = when (enabledElement) {
            null -> null
            is JsonArray -> {
                val ids = LinkedHashSet<String>(enabledElement.size)
                enabledElement.forEachIndexed { index, value ->
                    val id = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: return DnrPersistedLoad.Corrupt("enabledRulesetIds[$index] must be a string")
                    if (!isRulesetId(id)) return DnrPersistedLoad.Corrupt("enabledRulesetIds[$index] is not a ruleset id")
                    if (!ids.add(id)) return DnrPersistedLoad.Corrupt("enabledRulesetIds contains a duplicate")
                }
                ids
            }
            else -> return DnrPersistedLoad.Corrupt("enabledRulesetIds must be an array")
        }
        val disabledElement = root["disabledStaticRules"]
        val disabled = when (disabledElement) {
            null -> emptyMap()
            is JsonObject -> {
                val result = LinkedHashMap<String, Set<Int>>()
                for ((rulesetId, value) in disabledElement) {
                    if (!isRulesetId(rulesetId)) {
                        return DnrPersistedLoad.Corrupt("disabledStaticRules has an invalid ruleset id")
                    }
                    val array = value as? JsonArray
                        ?: return DnrPersistedLoad.Corrupt("disabledStaticRules.$rulesetId must be an array")
                    if (array.size > staticLimits.maxDisabledRuleIdsPerRuleset) {
                        return DnrPersistedLoad.Corrupt("disabledStaticRules.$rulesetId exceeds its limit")
                    }
                    val ids = LinkedHashSet<Int>(array.size)
                    array.forEachIndexed { index, element ->
                        val id = (element as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                            ?: return DnrPersistedLoad.Corrupt("disabledStaticRules.$rulesetId[$index] must be an integer")
                        if (id < 1) return DnrPersistedLoad.Corrupt("disabled rule ids must be positive")
                        if (!ids.add(id)) return DnrPersistedLoad.Corrupt("disabledStaticRules.$rulesetId contains a duplicate")
                    }
                    result[rulesetId] = ids
                }
                result
            }
            else -> return DnrPersistedLoad.Corrupt("disabledStaticRules must be an object")
        }
        return DnrPersistedLoad.Loaded(
            DnrPersistedState(
                dynamicRules = dynamicRules,
                enabledRulesetIds = enabled,
                disabledStaticRules = disabled,
            ),
        )
    }

    fun save(extensionId: String, state: DnrPersistedState) {
        val file = fileFor(extensionId) ?: throw IOException("invalid extension id")
        val text = encode(state).toString()
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > staticLimits.maxPersistedStateBytes) {
            throw IOException("persisted state is ${bytes.size} bytes; limit is ${staticLimits.maxPersistedStateBytes}")
        }
        val temporary = Files.createTempFile(root, ".dnr-", ".tmp")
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
                Files.move(
                    temporary,
                    file,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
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
            throw IOException("persisted state cannot be deleted", exception)
        }
    }

    private fun fileFor(extensionId: String): Path? {
        if (!EXTENSION_ID.matches(extensionId)) return null
        return root.resolve("dnr-$extensionId.json")
    }

    private fun encode(state: DnrPersistedState): JsonObject = buildJsonObject {
        put("schema", SCHEMA_VERSION)
        put("dynamicRules", state.dynamicRules)
        state.enabledRulesetIds?.let { ids ->
            put("enabledRulesetIds", buildJsonArray { ids.sorted().forEach { add(JsonPrimitive(it)) } })
        }
        putJsonObject("disabledStaticRules") {
            for ((rulesetId, ids) in state.disabledStaticRules.toSortedMap()) {
                if (ids.isEmpty()) continue
                put(rulesetId, buildJsonArray { ids.sorted().forEach { add(JsonPrimitive(it)) } })
            }
        }
    }

    private fun isRulesetId(id: String): Boolean =
        RULESET_ID.matches(id) && id.length <= staticLimits.maxRulesetIdChars

    private companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_JSON_DEPTH = 32
        val EXTENSION_ID = Regex("[a-z0-9_-]{1,128}")
        val RULESET_ID = Regex("[A-Za-z0-9_-]{1,64}")
        val STATE_KEYS = setOf("schema", "dynamicRules", "enabledRulesetIds", "disabledStaticRules")
        val JSON = Json {
            isLenient = false
            allowTrailingComma = false
            allowComments = false
            allowSpecialFloatingPointValues = false
        }
    }
}
