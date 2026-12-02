package dev.cem.network.dnr

import dev.cem.runtime.install.InstalledExtension
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * One `declarative_net_request.rule_resources` entry from an installed manifest.
 *
 * [resourcePath] is the normalized snapshot path. [enabledByDefault] is only the manifest
 * default; the user-visible enabled set can be changed by `updateEnabledRulesets` and persisted.
 * Neither field grants permission. The runtime must also verify the extension's live
 * `declarativeNetRequest` permission, enablement and installation generation before loading.
 */
internal data class DeclaredStaticRuleset(
    val id: String,
    val resourcePath: String,
    val enabledByDefault: Boolean,
    /** Position in the manifest's `rule_resources` array, used for issue paths. */
    val manifestIndex: Int,
)

internal sealed interface DnrDeclarationResult {
    data class Accepted(val rulesets: List<DeclaredStaticRuleset>) : DnrDeclarationResult

    data class Rejected(val issues: List<DnrIssue>) : DnrDeclarationResult
}

/**
 * Parses and loads manifest-declared static rulesets from an installation snapshot.
 *
 * Static rules are immutable package resources. This object never accepts a filesystem path from
 * an extension or page: paths are validated against the same component grammar as installation
 * payloads and then resolved through [InstalledExtension], which enforces the snapshot bounds.
 */
internal object DnrStaticRulesets {
    private val RULESET_ID = Regex("[A-Za-z0-9_-]{1,64}")
    private val DNR_KEYS = setOf("rule_resources")
    private val RULESET_KEYS = setOf("id", "enabled", "path")

    fun parseDeclarations(
        manifest: JsonObject,
        staticLimits: DnrStaticLimits = DnrStaticLimits.DEFAULT,
    ): DnrDeclarationResult {
        val declaration = manifest["declarative_net_request"] ?: return DnrDeclarationResult.Accepted(emptyList())
        if (declaration !is JsonObject) {
            return DnrDeclarationResult.Rejected(
                listOf(
                    DnrIssue(
                        "$.declarative_net_request",
                        DnrIssueCode.WRONG_TYPE,
                        "declarative_net_request must be an object",
                    ),
                ),
            )
        }
        val issues = mutableListOf<DnrIssue>()
        for (key in declaration.keys) {
            if (key !in DNR_KEYS) {
                issues += DnrIssue(
                    "$.declarative_net_request.$key",
                    DnrIssueCode.UNKNOWN_FIELD,
                    "unsupported declarative_net_request field '$key'",
                )
            }
        }
        val resources = declaration["rule_resources"]
        if (resources == null) {
            issues += DnrIssue(
                "$.declarative_net_request.rule_resources",
                DnrIssueCode.MISSING_FIELD,
                "rule_resources is required when declarative_net_request is present",
            )
            return DnrDeclarationResult.Rejected(issues)
        }
        if (resources !is JsonArray) {
            issues += DnrIssue(
                "$.declarative_net_request.rule_resources",
                DnrIssueCode.WRONG_TYPE,
                "rule_resources must be an array",
            )
            return DnrDeclarationResult.Rejected(issues)
        }
        if (resources.size > staticLimits.maxRulesetsPerExtension) {
            issues += DnrIssue(
                "$.declarative_net_request.rule_resources",
                DnrIssueCode.LIMIT_EXCEEDED,
                "rule_resources has ${resources.size} entries; limit is ${staticLimits.maxRulesetsPerExtension}",
            )
            return DnrDeclarationResult.Rejected(issues)
        }

        val accepted = ArrayList<DeclaredStaticRuleset>(resources.size)
        val ids = HashSet<String>()
        val paths = HashSet<String>()
        resources.forEachIndexed { index, element ->
            val path = "$.declarative_net_request.rule_resources[$index]"
            if (element !is JsonObject) {
                issues += DnrIssue(path, DnrIssueCode.WRONG_TYPE, "ruleset must be an object")
                return@forEachIndexed
            }
            for (key in element.keys) {
                if (key !in RULESET_KEYS) {
                    issues += DnrIssue(
                        "$path.$key",
                        DnrIssueCode.UNKNOWN_FIELD,
                        "unsupported ruleset field '$key'",
                    )
                }
            }
            val id = readString(element["id"], "$path.id", issues) ?: return@forEachIndexed
            if (!RULESET_ID.matches(id) || id.length > staticLimits.maxRulesetIdChars) {
                issues += DnrIssue(
                    "$path.id",
                    DnrIssueCode.INVALID_KEY,
                    "ruleset id must match [A-Za-z0-9_-] and be at most ${staticLimits.maxRulesetIdChars} characters",
                )
                return@forEachIndexed
            }
            if (!ids.add(id)) {
                issues += DnrIssue("$path.id", DnrIssueCode.INVALID_KEY, "duplicate ruleset id '$id'")
                return@forEachIndexed
            }
            val enabled = readBoolean(element["enabled"], "$path.enabled", issues) ?: return@forEachIndexed
            val rawPath = readString(element["path"], "$path.path", issues) ?: return@forEachIndexed
            val normalized = normalizeResourcePath(rawPath, staticLimits) ?: run {
                issues += DnrIssue(
                    "$path.path",
                    DnrIssueCode.INVALID_VALUE,
                    "ruleset path must be a relative snapshot path without '.', '..', query or fragment",
                )
                return@forEachIndexed
            }
            if (!paths.add(normalized)) {
                issues += DnrIssue("$path.path", DnrIssueCode.INVALID_VALUE, "duplicate ruleset path '$normalized'")
                return@forEachIndexed
            }
            accepted += DeclaredStaticRuleset(id, normalized, enabled, index)
        }
        return if (issues.isEmpty()) {
            DnrDeclarationResult.Accepted(accepted)
        } else {
            DnrDeclarationResult.Rejected(issues)
        }
    }

    /**
     * Streams one static ruleset from the installation snapshot. The resource size is checked
     * before any read so an oversized ruleset is rejected without allocating its bytes.
     */
    fun loadRuleset(
        extension: InstalledExtension,
        declaration: DeclaredStaticRuleset,
        key: RulesetKey,
        limits: DnrLimits = DnrLimits.DEFAULT,
        staticLimits: DnrStaticLimits = DnrStaticLimits.DEFAULT,
    ): DnrRulesetResult {
        val size = extension.resourceSize(declaration.resourcePath)
            ?: return rejected(
                "$",
                DnrIssueCode.NOT_FOUND,
                "static ruleset resource '${declaration.resourcePath}' is missing from the installation snapshot",
            )
        if (size > staticLimits.maxRulesetBytes) {
            return rejected(
                "$",
                DnrIssueCode.LIMIT_EXCEEDED,
                "static ruleset is $size bytes; limit is ${staticLimits.maxRulesetBytes}",
            )
        }
        val bytes = extension.readResource(declaration.resourcePath, staticLimits.maxRulesetBytes)
            ?: return rejected(
                "$",
                DnrIssueCode.NOT_FOUND,
                "static ruleset resource '${declaration.resourcePath}' is not readable",
            )
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            InputStreamReader(ByteArrayInputStream(bytes), decoder).use { reader ->
                DnrStreamingRuleParser.parse(reader, key, limits, staticLimits)
            }
        } catch (_: IOException) {
            rejected("$", DnrIssueCode.INVALID_VALUE, "static ruleset is not valid UTF-8")
        }
    }

    /**
     * Converts a manifest-declared resource path to a snapshot key. A single leading `/` is
     * accepted because real packages use extension-root-relative paths.
     */
    internal fun normalizeResourcePath(
        raw: String,
        staticLimits: DnrStaticLimits = DnrStaticLimits.DEFAULT,
    ): String? {
        if (raw.isEmpty() || raw.length > staticLimits.maxRulesetPathChars) return null
        if (raw.any { it.isWhitespace() || it.isISOControl() }) return null
        if (raw.contains('\\') || raw.contains(':') || raw.contains('?') || raw.contains('#')) return null
        val relative = raw.removePrefix("/")
        if (relative.isEmpty()) return null
        val segments = relative.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        return relative
    }

    private fun readString(element: JsonElement?, path: String, issues: MutableList<DnrIssue>): String? {
        if (element == null) {
            issues += DnrIssue(path, DnrIssueCode.MISSING_FIELD, "field is required")
            return null
        }
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive is kotlinx.serialization.json.JsonNull || !primitive.isString) {
            issues += DnrIssue(path, DnrIssueCode.WRONG_TYPE, "field must be a string")
            return null
        }
        if (primitive.content.isEmpty()) {
            issues += DnrIssue(path, DnrIssueCode.INVALID_VALUE, "field must not be empty")
            return null
        }
        return primitive.content
    }

    private fun readBoolean(element: JsonElement?, path: String, issues: MutableList<DnrIssue>): Boolean? {
        if (element == null) {
            issues += DnrIssue(path, DnrIssueCode.MISSING_FIELD, "enabled is required")
            return null
        }
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            issues += DnrIssue(path, DnrIssueCode.WRONG_TYPE, "enabled must be a boolean")
            return null
        }
        val value = primitive.booleanOrNull
        if (value == null) {
            issues += DnrIssue(path, DnrIssueCode.INVALID_VALUE, "enabled must be a boolean")
            return null
        }
        return value
    }

    private fun rejected(path: String, code: DnrIssueCode, message: String): DnrRulesetResult.Rejected =
        DnrRulesetResult.Rejected(listOf(DnrIssue(path, code, message)))
}

/** Actions that Chrome only permits with host access. */
internal fun DnrAction.requiresHostAccess(): Boolean =
    this is DnrAction.Redirect || this is DnrAction.ModifyHeaders

/** Reads a JSON integer array as rule IDs. Used by update APIs; duplicates are rejected. */
internal fun readRuleIds(element: JsonElement?, path: String): List<Int> {
    if (element == null) return emptyList()
    val array = element as? JsonArray ?: throw IllegalArgumentException("$path must be an array")
    val ids = ArrayList<Int>(array.size)
    val seen = HashSet<Int>()
    array.forEachIndexed { index, value ->
        val primitive = value as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw IllegalArgumentException("$path[$index] must be an integer")
        }
        val id = primitive.intOrNull ?: throw IllegalArgumentException("$path[$index] must be an integer")
        if (id < 1) throw IllegalArgumentException("$path[$index] must be at least 1")
        if (!seen.add(id)) throw IllegalArgumentException("$path contains duplicate rule id $id")
        ids += id
    }
    return ids
}
