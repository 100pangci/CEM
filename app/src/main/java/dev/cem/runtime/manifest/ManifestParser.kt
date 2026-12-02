package dev.cem.runtime.manifest

import dev.cem.contract.JsonScanError
import dev.cem.contract.JsonScanResult
import dev.cem.contract.StrictJsonPreScan
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Strict parser for the minimal MV3 manifest understood by the Phase 1 runtime.
 *
 * The parser never touches Chrome and never executes a script. It accepts only
 * the fields implemented below. Any field outside that support boundary is
 * reported as `UNKNOWN_FIELD` or `UNSUPPORTED_FIELD`; it is never ignored.
 */
object ManifestParser {
    private val json = Json {
        isLenient = false
        allowTrailingComma = false
        allowComments = false
        allowSpecialFloatingPointValues = false
    }

    private val SUPPORTED_TOP_LEVEL = setOf(
        "manifest_version",
        "name",
        "version",
        "content_scripts",
        "permissions",
        "key",
        "icons",
        "description",
        "short_name",
        "version_name",
        "update_url",
    )

    private val KNOWN_UNSUPPORTED_TOP_LEVEL = setOf(
        "action",
        "author",
        "background",
        "browser_action",
        "chrome_settings_overrides",
        "chrome_url_overrides",
        "commands",
        "content_security_policy",
        "declarative_net_request",
        "default_locale",
        "devtools_page",
        "enterprise",
        "externally_connectable",
        "file_browser_handlers",
        "homepage_url",
        "host_permissions",
        "incognito",
        "minimum_chrome_version",
        "oauth2",
        "offline_enabled",
        "omnibox",
        "optional_host_permissions",
        "optional_permissions",
        "options_page",
        "options_ui",
        "page_action",
        "requirements",
        "sandbox",
        "side_panel",
        "sidebar_action",
        "storage",
        "tts_engine",
        "web_accessible_resources",
    )

    private val SUPPORTED_CONTENT_SCRIPT = setOf(
        "matches",
        "exclude_matches",
        "js",
        "run_at",
        "world",
        "all_frames",
    )

    private val KNOWN_UNSUPPORTED_CONTENT_SCRIPT = setOf(
        "css",
        "exclude_globs",
        "include_globs",
        "match_about_blank",
        "match_origin_as_fallback",
    )

    fun parse(
        text: String,
        limits: ManifestLimits = ManifestLimits.DEFAULT,
    ): ManifestParseResult {
        if (text.length > limits.maxManifestChars) {
            return rejected(
                path = "$",
                code = ManifestIssueCode.LIMIT_EXCEEDED,
                message = "manifest is ${text.length} characters; limit is ${limits.maxManifestChars}",
            )
        }

        when (val scan = StrictJsonPreScan.scan(text, limits.maxJsonDepth)) {
            JsonScanResult.Ok -> Unit
            is JsonScanResult.Failed -> {
                val code = when (scan.error) {
                    JsonScanError.DUPLICATE_KEY -> ManifestIssueCode.DUPLICATE_KEY
                    JsonScanError.NESTING_TOO_DEEP -> ManifestIssueCode.LIMIT_EXCEEDED
                    JsonScanError.MALFORMED -> ManifestIssueCode.INVALID_JSON
                }
                return rejected("$", code, "manifest JSON rejected: ${scan.error}")
            }
        }
        val root = try {
            json.parseToJsonElement(text)
        } catch (exception: SerializationException) {
            return rejected(
                path = "$",
                code = ManifestIssueCode.INVALID_JSON,
                message = "manifest is not valid JSON: ${exception.message}",
            )
        } catch (exception: IllegalArgumentException) {
            return rejected(
                path = "$",
                code = ManifestIssueCode.INVALID_JSON,
                message = "manifest is not valid JSON: ${exception.message}",
            )
        }

        if (root !is JsonObject) {
            return rejected(
                path = "$",
                code = ManifestIssueCode.WRONG_TYPE,
                message = "manifest root must be a JSON object",
            )
        }
        if (exceedsDepth(root, limits.maxJsonDepth)) {
            return rejected(
                path = "$",
                code = ManifestIssueCode.LIMIT_EXCEEDED,
                message = "JSON nesting exceeds ${limits.maxJsonDepth}",
            )
        }

        return Validation(limits).validate(root)
    }

    fun parseOrThrow(
        text: String,
        limits: ManifestLimits = ManifestLimits.DEFAULT,
    ): ExtensionManifest = when (val result = parse(text, limits)) {
        is ManifestParseResult.Accepted -> result.manifest
        is ManifestParseResult.Rejected -> throw ManifestValidationException(result.issues)
    }

    /**
     * Installation compatibility entry point.
     *
     * [parse] stays the legacy strict execution view: it rejects every declaration
     * outside the currently schedulable subset. This entry point instead accepts a
     * structurally valid MV3 manifest, retains common declarations, and exposes only
     * the subset that is proven executable through [InstallableManifest.runtimeManifest].
     */
    fun parseForInstallation(
        text: String,
        limits: ManifestLimits = ManifestLimits.DEFAULT,
    ): InstallManifestParseResult = InstallManifestParser.parse(text, limits)

    fun parseForInstallationOrThrow(
        text: String,
        limits: ManifestLimits = ManifestLimits.DEFAULT,
    ): InstallableManifest = when (val result = parseForInstallation(text, limits)) {
        is InstallManifestParseResult.Accepted -> result.manifest
        is InstallManifestParseResult.Rejected -> throw ManifestValidationException(result.issues)
    }

    private class Validation(private val limits: ManifestLimits) {
        private val issues = mutableListOf<ManifestIssue>()

        fun validate(root: JsonObject): ManifestParseResult {
            checkFields(root, "$", SUPPORTED_TOP_LEVEL, KNOWN_UNSUPPORTED_TOP_LEVEL)
            validateMetadata(root)

            val manifestVersion = readManifestVersion(root)
            val name = readName(root)
            val version = readVersion(root)
            val contentScripts = readContentScripts(root)
            val permissions = readPermissions(root)
            val key = readKey(root)
            val icons = readIcons(root)

            if (issues.isNotEmpty()) {
                return ManifestParseResult.Rejected(issues.toList())
            }

            return ManifestParseResult.Accepted(
                ExtensionManifest(
                    manifestVersion = manifestVersion!!,
                    name = name!!,
                    version = version!!,
                    contentScripts = contentScripts,
                    permissions = permissions,
                    key = key,
                    icons = icons,
                ),
            )
        }

        private fun validateMetadata(root: JsonObject) {
            for (key in listOf("description", "short_name", "version_name")) {
                if (key !in root) continue
                val path = "$.${key}"
                val value = readRequiredString(root, key, path) ?: continue
                if (value.length > 4096) report(path, ManifestIssueCode.LIMIT_EXCEEDED, "metadata exceeds the string limit")
            }
            if ("update_url" in root) {
                val path = "$.update_url"
                val value = readRequiredString(root, "update_url", path) ?: return
                // Metadata only. The installer never fetches a manifest-provided URL.
                if (value != "https://clients2.google.com/service/update2/crx") {
                    report(path, ManifestIssueCode.UNSUPPORTED_VALUE, "only the fixed Chrome Web Store update URL is recognized")
                }
            }
        }

        private fun readIcons(root: JsonObject): Map<Int, String> {
            val element = root["icons"] ?: return emptyMap()
            if (element !is JsonObject) {
                report("$.icons", ManifestIssueCode.WRONG_TYPE, "icons must be an object")
                return emptyMap()
            }
            if (element.size > 16) {
                report("$.icons", ManifestIssueCode.LIMIT_EXCEEDED, "too many icon sizes")
                return emptyMap()
            }
            return buildMap {
                for ((size, value) in element) {
                    val pixels = size.toIntOrNull()
                    val resource = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (pixels == null || pixels !in 1..1024 || pixels.toString() != size || resource == null) {
                        report("$.icons", ManifestIssueCode.INVALID_VALUE, "icons require numeric pixel keys and string paths")
                    } else if (validateResourcePath(resource, "$.icons.$size")) {
                        put(pixels, resource)
                    }
                }
            }
        }

        private fun readPermissions(root: JsonObject): Set<String> {
            val element = root["permissions"] ?: return emptySet()
            if (element !is JsonArray) {
                report("$.permissions", ManifestIssueCode.WRONG_TYPE, "permissions must be an array")
                return emptySet()
            }
            if (element.size > limits.maxPatternsPerList) {
                report("$.permissions", ManifestIssueCode.LIMIT_EXCEEDED, "too many permissions")
                return emptySet()
            }
            val permissions = mutableSetOf<String>()
            element.forEachIndexed { index, permission ->
                val path = "$.permissions[$index]"
                when {
                    permission !is JsonPrimitive || !permission.isString ->
                        report(path, ManifestIssueCode.WRONG_TYPE, "permission must be a string")
                    permission.content != "storage" ->
                        report(path, ManifestIssueCode.UNSUPPORTED_VALUE, "only the storage permission is supported")
                    !permissions.add(permission.content) ->
                        report(path, ManifestIssueCode.INVALID_VALUE, "duplicate permission")
                }
            }
            return permissions
        }

        private fun readKey(root: JsonObject): String? {
            if ("key" !in root) return null
            val path = "$.key"
            val key = readRequiredString(root, "key", path) ?: return null
            val valid = key.length in 1..4096 && try {
                val bytes = Base64.getDecoder().decode(key)
                val spec = X509EncodedKeySpec(bytes)
                listOf("RSA", "EC").any { algorithm ->
                    try {
                        KeyFactory.getInstance(algorithm).generatePublic(spec).encoded.contentEquals(bytes)
                    } catch (_: GeneralSecurityException) {
                        false
                    }
                }
            } catch (_: IllegalArgumentException) {
                false
            }
            if (!valid) {
                report(path, ManifestIssueCode.INVALID_VALUE, "key must encode a supported DER public key")
                return null
            }
            return key
        }

        private fun checkFields(
            obj: JsonObject,
            path: String,
            supported: Set<String>,
            knownUnsupported: Set<String>,
        ) {
            for (key in obj.keys) {
                when {
                    key in supported -> Unit
                    key in knownUnsupported -> report(
                        child(path, key),
                        ManifestIssueCode.UNSUPPORTED_FIELD,
                        "field '$key' is recognised but is outside the Phase 1 support boundary",
                    )
                    else -> report(
                        child(path, key),
                        ManifestIssueCode.UNKNOWN_FIELD,
                        "field '$key' is not part of the supported MV3 subset",
                    )
                }
            }
        }

        private fun readManifestVersion(root: JsonObject): Int? {
            val path = "$.manifest_version"
            val element = root["manifest_version"]
            if (element == null) {
                report(path, ManifestIssueCode.MISSING_FIELD, "manifest_version is required")
                return null
            }
            val primitive = element as? JsonPrimitive
            if (primitive == null || primitive is JsonNull || primitive.isString) {
                report(path, ManifestIssueCode.WRONG_TYPE, "manifest_version must be the integer 3")
                return null
            }
            val value = primitive.intOrNull
            if (value == null) {
                report(path, ManifestIssueCode.INVALID_VALUE, "manifest_version must be the integer 3")
                return null
            }
            if (value != 3) {
                report(
                    path,
                    ManifestIssueCode.UNSUPPORTED_VALUE,
                    "only Manifest V3 is supported, got manifest_version $value",
                )
                return null
            }
            return value
        }

        private fun readName(root: JsonObject): String? {
            val path = "$.name"
            val name = readRequiredString(root, "name", path) ?: return null
            if (name.isBlank()) {
                report(path, ManifestIssueCode.INVALID_VALUE, "name must not be blank")
            }
            if (name.length > limits.maxNameChars) {
                report(
                    path,
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "name is ${name.length} characters; limit is ${limits.maxNameChars}",
                )
            }
            if (name.any { it.isISOControl() }) {
                report(path, ManifestIssueCode.INVALID_VALUE, "name must not contain control characters")
            }
            return name
        }

        private fun readVersion(root: JsonObject): ExtensionVersion? {
            val path = "$.version"
            val text = readRequiredString(root, "version", path) ?: return null
            if (text.length > limits.maxVersionChars) {
                report(
                    path,
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "version is ${text.length} characters; limit is ${limits.maxVersionChars}",
                )
                return null
            }
            val error = versionError(text)
            if (error != null) {
                report(path, ManifestIssueCode.INVALID_VALUE, error)
                return null
            }
            return ExtensionVersion(text)
        }

        private fun readContentScripts(root: JsonObject): List<ContentScript> {
            val path = "$.content_scripts"
            val element = root["content_scripts"] ?: return emptyList()
            if (element !is JsonArray) {
                report(path, ManifestIssueCode.WRONG_TYPE, "content_scripts must be an array")
                return emptyList()
            }
            if (element.size > limits.maxContentScripts) {
                report(
                    path,
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "content_scripts has ${element.size} entries; limit is ${limits.maxContentScripts}",
                )
            }

            val scripts = mutableListOf<ContentScript>()
            element.forEachIndexed { index, item ->
                if (item !is JsonObject) {
                    report(
                        "$path[$index]",
                        ManifestIssueCode.WRONG_TYPE,
                        "content script entry must be an object",
                    )
                } else {
                    parseContentScript(index, item)?.let(scripts::add)
                }
            }
            return scripts
        }

        private fun parseContentScript(index: Int, obj: JsonObject): ContentScript? {
            val path = "$.content_scripts[$index]"
            checkFields(obj, path, SUPPORTED_CONTENT_SCRIPT, KNOWN_UNSUPPORTED_CONTENT_SCRIPT)
            val issueCountBefore = issues.size

            val matches = readPatternList(obj, "matches", "$path.matches", required = true)
            val excludeMatches = readPatternList(obj, "exclude_matches", "$path.exclude_matches", required = false)
            val js = readJsList(obj, "$path.js")
            val runAt = readRunAt(obj, "$path.run_at")
            val world = readWorld(obj, "$path.world")
            val allFrames = readAllFrames(obj, "$path.all_frames")

            if (issues.size != issueCountBefore) return null
            return ContentScript(
                matches = matches,
                excludeMatches = excludeMatches,
                js = js,
                runAt = runAt,
                world = world,
                allFrames = allFrames,
            )
        }

        private fun readPatternList(
            obj: JsonObject,
            key: String,
            path: String,
            required: Boolean,
        ): List<MatchPattern> {
            val element = obj[key]
            if (element == null) {
                if (required) {
                    report(path, ManifestIssueCode.MISSING_FIELD, "$key is required")
                }
                return emptyList()
            }
            if (element !is JsonArray) {
                report(path, ManifestIssueCode.WRONG_TYPE, "$key must be an array")
                return emptyList()
            }
            if (required && element.isEmpty()) {
                report(path, ManifestIssueCode.INVALID_VALUE, "$key must contain at least one pattern")
            }
            if (element.size > limits.maxPatternsPerList) {
                report(
                    path,
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "$key has ${element.size} entries; limit is ${limits.maxPatternsPerList}",
                )
            }

            val patterns = mutableListOf<MatchPattern>()
            element.forEachIndexed { index, item ->
                val itemPath = "$path[$index]"
                val primitive = item as? JsonPrimitive
                if (primitive == null || primitive is JsonNull || !primitive.isString) {
                    report(itemPath, ManifestIssueCode.WRONG_TYPE, "match pattern must be a string")
                    return@forEachIndexed
                }
                try {
                    patterns += MatchPattern.parse(primitive.content, limits.maxMatchPatternChars)
                } catch (exception: InvalidMatchPatternException) {
                    report(
                        itemPath,
                        ManifestIssueCode.INVALID_MATCH_PATTERN,
                        "${exception.code.name.lowercase()}: ${exception.message}",
                    )
                }
            }
            return patterns
        }

        private fun readJsList(obj: JsonObject, path: String): List<String> {
            val element = obj["js"]
            if (element == null) {
                report(path, ManifestIssueCode.MISSING_FIELD, "js is required; CSS-only content scripts are not supported")
                return emptyList()
            }
            if (element !is JsonArray) {
                report(path, ManifestIssueCode.WRONG_TYPE, "js must be an array")
                return emptyList()
            }
            if (element.isEmpty()) {
                report(path, ManifestIssueCode.INVALID_VALUE, "js must contain at least one script")
            }
            if (element.size > limits.maxJsFiles) {
                report(
                    path,
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "js has ${element.size} entries; limit is ${limits.maxJsFiles}",
                )
            }

            val resources = mutableListOf<String>()
            element.forEachIndexed { index, item ->
                val itemPath = "$path[$index]"
                val primitive = item as? JsonPrimitive
                if (primitive == null || primitive is JsonNull || !primitive.isString) {
                    report(itemPath, ManifestIssueCode.WRONG_TYPE, "script path must be a string")
                    return@forEachIndexed
                }
                if (validateResourcePath(primitive.content, itemPath)) {
                    resources += primitive.content
                }
            }
            return resources
        }

        private fun validateResourcePath(raw: String, path: String): Boolean {
            if (raw.isEmpty()) {
                report(path, ManifestIssueCode.INVALID_RESOURCE_PATH, "resource path must not be empty")
                return false
            }
            if (raw.length > limits.maxResourcePathChars) {
                report(
                    path,
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "resource path is ${raw.length} characters; limit is ${limits.maxResourcePathChars}",
                )
                return false
            }
            if (raw.any { it.isWhitespace() || it.isISOControl() }) {
                report(
                    path,
                    ManifestIssueCode.INVALID_RESOURCE_PATH,
                    "resource path must not contain whitespace or control characters",
                )
                return false
            }
            if (raw.startsWith('/') || raw.startsWith('\\') || raw.contains('\\')) {
                report(
                    path,
                    ManifestIssueCode.INVALID_RESOURCE_PATH,
                    "resource path must be relative and must use '/' separators",
                )
                return false
            }
            if (raw.contains(':') || raw.contains('?') || raw.contains('#')) {
                report(
                    path,
                    ManifestIssueCode.INVALID_RESOURCE_PATH,
                    "resource path must not contain a scheme, query or fragment",
                )
                return false
            }
            val segments = raw.split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
                report(
                    path,
                    ManifestIssueCode.INVALID_RESOURCE_PATH,
                    "resource path must not contain empty, '.' or '..' segments",
                )
                return false
            }
            return true
        }

        private fun readRunAt(obj: JsonObject, path: String): RunAt {
            val element = obj["run_at"] ?: return RunAt.DOCUMENT_IDLE
            val primitive = element as? JsonPrimitive
            if (primitive == null || primitive is JsonNull || !primitive.isString) {
                report(path, ManifestIssueCode.WRONG_TYPE, "run_at must be a string")
                return RunAt.DOCUMENT_IDLE
            }
            return RunAt.fromWireName(primitive.content) ?: run {
                report(
                    path,
                    ManifestIssueCode.INVALID_VALUE,
                    "run_at must be one of document_start, document_end, document_idle",
                )
                RunAt.DOCUMENT_IDLE
            }
        }

        private fun readWorld(obj: JsonObject, path: String): World {
            val element = obj["world"] ?: return World.ISOLATED
            val primitive = element as? JsonPrimitive
            if (primitive == null || primitive is JsonNull || !primitive.isString) {
                report(path, ManifestIssueCode.WRONG_TYPE, "world must be a string")
                return World.ISOLATED
            }
            return when (primitive.content) {
                "ISOLATED" -> World.ISOLATED
                "MAIN" -> {
                    report(
                        path,
                        ManifestIssueCode.UNSUPPORTED_VALUE,
                        "world 'MAIN' is not supported; only ISOLATED is allowed",
                    )
                    World.ISOLATED
                }
                else -> {
                    report(path, ManifestIssueCode.INVALID_VALUE, "world must be ISOLATED")
                    World.ISOLATED
                }
            }
        }

        private fun readAllFrames(obj: JsonObject, path: String): Boolean {
            val element = obj["all_frames"] ?: return false
            val primitive = element as? JsonPrimitive
            if (primitive == null || primitive is JsonNull || primitive.isString) {
                report(path, ManifestIssueCode.WRONG_TYPE, "all_frames must be a boolean")
                return false
            }
            val value = primitive.booleanOrNull
            if (value == null) {
                report(path, ManifestIssueCode.WRONG_TYPE, "all_frames must be a boolean")
                return false
            }
            return value
        }

        private fun readRequiredString(root: JsonObject, key: String, path: String): String? {
            val element = root[key]
            if (element == null) {
                report(path, ManifestIssueCode.MISSING_FIELD, "$key is required")
                return null
            }
            val primitive = element as? JsonPrimitive
            if (primitive == null || primitive is JsonNull || !primitive.isString) {
                report(path, ManifestIssueCode.WRONG_TYPE, "$key must be a string")
                return null
            }
            return primitive.content
        }

        private fun versionError(text: String): String? {
            if (text.isEmpty()) return "version must not be empty"
            val components = text.split('.')
            if (components.size !in 1..4) {
                return "version must contain one to four dot-separated integers"
            }
            for (component in components) {
                if (component.isEmpty()) {
                    return "version components must not be empty"
                }
                if (component.length > 5) {
                    return "version components must be at most 65535"
                }
                if (component.length > 1 && component.first() == '0') {
                    return "version components must not have leading zeros"
                }
                if (!component.all { it in '0'..'9' }) {
                    return "version components must be decimal integers"
                }
                val value = component.toIntOrNull() ?: return "version components must be at most 65535"
                if (value !in 0..65535) {
                    return "version components must be at most 65535"
                }
            }
            return null
        }

        private fun report(path: String, code: ManifestIssueCode, message: String) {
            issues += ManifestIssue(path, code, message)
        }
    }

    private fun exceedsDepth(root: JsonElement, maxDepth: Int): Boolean {
        val stack = ArrayDeque<Pair<JsonElement, Int>>()
        stack.addLast(root to 1)
        while (stack.isNotEmpty()) {
            val (element, depth) = stack.removeLast()
            if (depth > maxDepth) return true
            when (element) {
                is JsonObject -> element.values.forEach { stack.addLast(it to depth + 1) }
                is JsonArray -> element.forEach { stack.addLast(it to depth + 1) }
                else -> Unit
            }
        }
        return false
    }

    private fun child(path: String, key: String): String = "$path.$key"

    private fun rejected(
        path: String,
        code: ManifestIssueCode,
        message: String,
    ): ManifestParseResult = ManifestParseResult.Rejected(
        listOf(ManifestIssue(path, code, message)),
    )
}
