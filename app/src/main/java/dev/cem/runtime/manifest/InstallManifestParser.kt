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
 * Installation compatibility parser for MV3 manifests.
 *
 * The legacy [ManifestParser.parse] is intentionally strict: it only accepts the
 * exact subset the runtime can schedule today. Reusing it at install time would
 * either reject common, valid extensions or force callers to loosen scheduling
 * checks. This parser keeps those concerns separate:
 *
 * - structural/type/value errors reject installation, exactly like the legacy parser;
 * - recognised MV3 declarations outside the execution subset are accepted and
 *   reported through [InstallableManifest.unsupported];
 * - unknown permissions, scheduling fields and top-level declarations are never
 *   dropped silently. They are reported as [ManifestSupport.UNKNOWN] and withheld
 *   from [InstallableManifest.runtimeManifest]. An unknown top-level declaration
 *   still allows installation but suppresses the whole execution subset, because
 *   CEM cannot prove the manifest's scheduling semantics.
 *
 * The returned [InstallableManifest.runtimeManifest] is the only value that may be
 * handed to the legacy scheduling runtime.
 */
/**
 * Chrome API permissions CEM recognises as valid but does not implement.
 * Unknown names are classified separately and are never executable.
 */
private val KNOWN_CHROME_PERMISSIONS: Set<String> = setOf(
    "activeTab",
    "alarms",
    "background",
    "bookmarks",
    "browsingData",
    "certificateProvider",
    "clipboardRead",
    "clipboardWrite",
    "contentSettings",
    "contextMenus",
    "cookies",
    "debugger",
    "declarativeContent",
    "declarativeNetRequest",
    "declarativeNetRequestFeedback",
    "declarativeNetRequestWithHostAccess",
    "desktopCapture",
    "devtools",
    "dns",
    "downloads",
    "enterprise.deviceAttributes",
    "enterprise.hardwarePlatform",
    "enterprise.networkingAttributes",
    "enterprise.platformKeys",
    "favicon",
    "fontSettings",
    "gcm",
    "geolocation",
    "history",
    "identity",
    "identity.email",
    "idle",
    "management",
    "nativeMessaging",
    "notifications",
    "offscreen",
    "pageCapture",
    "platformKeys",
    "power",
    "printerProvider",
    "privacy",
    "processes",
    "proxy",
    "readingList",
    "scripting",
    "search",
    "sessions",
    "sidePanel",
    "storage",
    "system.cpu",
    "system.display",
    "system.memory",
    "system.storage",
    "tabCapture",
    "tabGroups",
    "tabs",
    "topSites",
    "tts",
    "ttsEngine",
    "unlimitedStorage",
    "userScripts",
    "vpnProvider",
    "wallpaper",
    "webAuthenticationProxy",
    "webNavigation",
    "webRequest",
    "webRequestBlocking",
)

private const val METADATA_MAX_CHARS = 4_096
private const val FIXED_UPDATE_URL = "https://clients2.google.com/service/update2/crx"

private val SUPPORTED_MATCH_SCHEMES = setOf("http", "https", "*")
private val UNSUPPORTED_MATCH_SCHEMES = setOf(
    "file",
    "ftp",
    "urn",
    "chrome",
    "chrome-extension",
)
private val INCOGNITO_VALUES = setOf("spanning", "split", "not_allowed")

private val METADATA_STRING_KEYS = setOf(
    "description",
    "short_name",
    "version_name",
    "author",
    "homepage_url",
    "default_locale",
)

private val EXECUTION_KEYS = setOf(
    "manifest_version",
    "name",
    "version",
    "icons",
    "key",
    "update_url",
    "offline_enabled",
    "incognito",
    "minimum_chrome_version",
    "permissions",
    "optional_permissions",
    "host_permissions",
    "optional_host_permissions",
    "content_scripts",
)

private val UNSUPPORTED_OBJECT_KEYS = setOf(
    "action",
    "background",
    "browser_action",
    "chrome_settings_overrides",
    "chrome_url_overrides",
    "commands",
    "cross_origin_embedder_policy",
    "cross_origin_opener_policy",
    "declarative_net_request",
    "export",
    "externally_connectable",
    "file_system_provider_capabilities",
    "oauth2",
    "omnibox",
    "options_ui",
    "page_action",
    "requirements",
    "sandbox",
    "side_panel",
    "sidebar_action",
    "storage",
    "theme",
    "theme_experiment",
    "tts_engine",
    "user_scripts",
)

private val UNSUPPORTED_ARRAY_KEYS = setOf(
    "event_rules",
    "file_browser_handlers",
    "input_components",
    "web_accessible_resources",
)

private val UNSUPPORTED_STRING_KEYS = setOf(
    "devtools_page",
    "options_page",
)

private val KNOWN_TOP_LEVEL: Set<String> =
    METADATA_STRING_KEYS +
        EXECUTION_KEYS +
        UNSUPPORTED_OBJECT_KEYS +
        UNSUPPORTED_ARRAY_KEYS +
        UNSUPPORTED_STRING_KEYS +
        setOf("content_security_policy")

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

private sealed interface PatternResult {
    data class Supported(val pattern: MatchPattern) : PatternResult
    data class Unsupported(val reason: String) : PatternResult
    data class Invalid(val code: MatchPatternErrorCode, val message: String) : PatternResult
}

private data class ResourcePathFailure(val code: ManifestIssueCode, val message: String)

object InstallManifestParser {
    /**
     * API permissions implemented by the current runtime. This deliberately
     * mirrors the Phase 1 installer capability and does not claim future support.
     */
    val EXECUTABLE_PERMISSIONS: Set<String> = setOf("storage")

    private val json = Json {
        isLenient = false
        allowTrailingComma = false
        allowComments = false
        allowSpecialFloatingPointValues = false
    }

    fun parse(
        text: String,
        limits: ManifestLimits = ManifestLimits.DEFAULT,
    ): InstallManifestParseResult {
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
    ): InstallableManifest = when (val result = parse(text, limits)) {
        is InstallManifestParseResult.Accepted -> result.manifest
        is InstallManifestParseResult.Rejected -> throw ManifestValidationException(result.issues)
    }

    private class Validation(private val limits: ManifestLimits) {
        private val issues = mutableListOf<ManifestIssue>()
        private val unsupported = mutableListOf<ManifestFeature>()
        private var hasUnknownTopLevel = false

        fun validate(root: JsonObject): InstallManifestParseResult {
            checkTopLevel(root)
            validateMetadata(root)
            validateUnsupportedDeclarations(root)
            validateResourceReferences(root)

            val manifestVersion = readManifestVersion(root)
            val name = readName(root)
            val version = readVersion(root)
            val key = readKey(root)
            val icons = readIcons(root)
            val permissions = readPermissions(root, "permissions", "$.permissions")
            val optionalPermissions =
                readPermissions(root, "optional_permissions", "$.optional_permissions")
            val hostPermissions = readHostPermissions(root, "host_permissions", "$.host_permissions")
            val optionalHostPermissions =
                readHostPermissions(root, "optional_host_permissions", "$.optional_host_permissions")
            val contentScripts = readContentScripts(root)
            contentScripts.forEach { unsupported += it.unsupported }

            if (issues.isNotEmpty()) {
                return InstallManifestParseResult.Rejected(issues.toList())
            }

            val executablePermissions: Set<String> = if (hasUnknownTopLevel) {
                emptySet()
            } else {
                permissions.filterTo(linkedSetOf()) {
                    it in InstallManifestParser.EXECUTABLE_PERMISSIONS
                }
            }
            val runtimeManifest = ExtensionManifest(
                manifestVersion = manifestVersion!!,
                name = name!!,
                version = version!!,
                contentScripts = if (hasUnknownTopLevel) {
                    emptyList()
                } else {
                    contentScripts.mapNotNull { it.executable }
                },
                permissions = executablePermissions,
                key = key,
                icons = icons,
            )

            return InstallManifestParseResult.Accepted(
                InstallableManifest(
                    manifestVersion = manifestVersion!!,
                    name = name!!,
                    version = version!!,
                    permissions = permissions,
                    optionalPermissions = optionalPermissions,
                    hostPermissions = hostPermissions,
                    optionalHostPermissions = optionalHostPermissions,
                    declaredContentScripts = contentScripts,
                    runtimeManifest = runtimeManifest,
                    key = key,
                    icons = icons,
                    rawManifest = root,
                    unsupported = unsupported.toList(),
                    hasUnknownTopLevelDeclarations = hasUnknownTopLevel,
                ),
            )
        }

        private fun checkTopLevel(root: JsonObject) {
            for (key in root.keys) {
                if (key !in KNOWN_TOP_LEVEL) {
                    // Chromium ignores unrecognised top-level keys. CEM retains the
                    // declaration as a compatibility gap, but cannot prove the
                    // manifest's execution semantics, so it withholds all scripts.
                    hasUnknownTopLevel = true
                    unsupported += ManifestFeature(
                        "$.$key",
                        key,
                        ManifestSupport.UNKNOWN,
                        "field '$key' is not recognised by CEM; installation is allowed " +
                            "but no content script is executed until the declaration is understood",
                    )
                }
            }
        }

        private fun validateMetadata(root: JsonObject) {
            for (key in METADATA_STRING_KEYS) {
                if (key !in root) continue
                val path = "$.$key"
                val value = readRequiredString(root, key, path) ?: continue
                if (value.length > METADATA_MAX_CHARS) {
                    report(
                        path,
                        ManifestIssueCode.LIMIT_EXCEEDED,
                        "metadata exceeds the $METADATA_MAX_CHARS character limit",
                    )
                }
            }
            if ("offline_enabled" in root) {
                readBoolean(root, "offline_enabled", "$.offline_enabled")
            }
            if ("update_url" in root) {
                val path = "$.update_url"
                val value = readRequiredString(root, "update_url", path)
                if (value != null && value != FIXED_UPDATE_URL) {
                    addUnsupported(
                        path,
                        "update_url",
                        "a custom update URL is retained but never fetched by CEM",
                    )
                }
            }
        }

        private fun validateUnsupportedDeclarations(root: JsonObject) {
            for (key in UNSUPPORTED_OBJECT_KEYS) {
                if (key !in root) continue
                val path = "$.$key"
                if (root[key] !is JsonObject) {
                    report(path, ManifestIssueCode.WRONG_TYPE, "$key must be an object")
                } else {
                    addUnsupported(path, key, "recognised MV3 declaration is not implemented by CEM")
                }
            }
            if ("content_security_policy" in root) {
                val path = "$.content_security_policy"
                val element = root["content_security_policy"]
                val valid = element is JsonObject ||
                    (element is JsonPrimitive && element !is JsonNull && element.isString)
                if (!valid) {
                    report(path, ManifestIssueCode.WRONG_TYPE, "content_security_policy must be an object")
                } else {
                    addUnsupported(
                        path,
                        "content_security_policy",
                        "CEM does not apply a manifest-provided content security policy",
                    )
                }
            }
            for (key in UNSUPPORTED_ARRAY_KEYS) {
                if (key !in root) continue
                val path = "$.$key"
                if (root[key] !is JsonArray) {
                    report(path, ManifestIssueCode.WRONG_TYPE, "$key must be an array")
                } else {
                    addUnsupported(path, key, "recognised MV3 declaration is not implemented by CEM")
                }
            }
            for (key in UNSUPPORTED_STRING_KEYS) {
                if (key !in root) continue
                val path = "$.$key"
                val value = readRequiredString(root, key, path)
                if (value != null) {
                    validateResourcePath(value, path)
                    addUnsupported(path, key, "extension pages are not implemented by CEM")
                }
            }
            if ("minimum_chrome_version" in root) {
                val path = "$.minimum_chrome_version"
                if (readRequiredString(root, "minimum_chrome_version", path) != null) {
                    addUnsupported(
                        path,
                        "minimum_chrome_version",
                        "CEM does not enforce a manifest-declared minimum Chrome build",
                    )
                }
            }
            if ("incognito" in root) {
                val path = "$.incognito"
                val value = readRequiredString(root, "incognito", path)
                if (value != null) {
                    if (value !in INCOGNITO_VALUES) {
                        report(
                            path,
                            ManifestIssueCode.INVALID_VALUE,
                            "incognito must be spanning, split or not_allowed",
                        )
                    } else {
                        addUnsupported(
                            path,
                            "incognito",
                            "incognito profiles are not implemented by CEM",
                        )
                    }
                }
            }
        }

        /**
         * Validates resource-reference syntax independently of whether CEM can
         * execute the declaration. This catches malformed paths without turning a
         * legal-but-unsupported declaration into an executable capability, and
         * without depending on the installer's filesystem checks.
         */
        private fun validateResourceReferences(root: JsonObject) {
            for (key in listOf("background", "action", "browser_action", "page_action")) {
                val value = root[key] as? JsonObject ?: continue
                val base = "$.$key"
                if (key == "background") {
                    validateOptionalResourcePath(value, "service_worker", "$base.service_worker", allowRootRelative = true)
                    validateOptionalResourcePath(value, "page", "$base.page")
                } else {
                    validateOptionalResourcePath(value, "default_popup", "$base.default_popup")
                    validateIconMap(value["default_icon"], "$base.default_icon")
                }
            }
            (root["options_ui"] as? JsonObject)?.let {
                validateOptionalResourcePath(it, "page", "$.options_ui.page")
            }
            (root["side_panel"] as? JsonObject)?.let {
                validateOptionalResourcePath(it, "default_path", "$.side_panel.default_path")
            }
            (root["storage"] as? JsonObject)?.let {
                validateOptionalResourcePath(it, "managed_schema", "$.storage.managed_schema")
            }
            (root["declarative_net_request"] as? JsonObject)?.let { request ->
                val rules = request["rule_resources"] as? JsonArray ?: return@let
                rules.forEachIndexed { index, item ->
                    val rule = item as? JsonObject ?: return@forEachIndexed
                    validateOptionalResourcePath(
                        rule,
                        "path",
                        "$.declarative_net_request.rule_resources[$index].path",
                        allowRootRelative = true,
                    )
                }
            }
            (root["web_accessible_resources"] as? JsonArray)?.forEachIndexed { index, item ->
                val base = "$.web_accessible_resources[$index]"
                when (item) {
                    is JsonPrimitive -> if (item !is JsonNull && item.isString) {
                        validateResourcePath(item.content, base, allowWildcard = true)
                    }
                    is JsonObject -> {
                        (item["resources"] as? JsonArray)?.forEachIndexed { resourceIndex, resource ->
                            val primitive = resource as? JsonPrimitive
                            if (primitive == null || primitive is JsonNull || !primitive.isString) {
                                report(
                                    "$base.resources[$resourceIndex]",
                                    ManifestIssueCode.WRONG_TYPE,
                                    "resource path must be a string",
                                )
                            } else {
                                validateResourcePath(
                                    primitive.content,
                                    "$base.resources[$resourceIndex]",
                                    allowWildcard = true,
                                    allowRootRelative = true,
                                )
                            }
                        }
                        (item["matches"] as? JsonArray)?.forEachIndexed { matchIndex, match ->
                            val primitive = match as? JsonPrimitive
                            if (primitive == null || primitive is JsonNull || !primitive.isString) {
                                report(
                                    "$base.matches[$matchIndex]",
                                    ManifestIssueCode.WRONG_TYPE,
                                    "match pattern must be a string",
                                )
                            } else {
                                val result = classifyPattern(primitive.content)
                                if (result is PatternResult.Invalid) {
                                    report(
                                        "$base.matches[$matchIndex]",
                                        ManifestIssueCode.INVALID_MATCH_PATTERN,
                                        "${result.code.name.lowercase()}: ${result.message}",
                                    )
                                }
                            }
                        }
                    }
                    is JsonArray -> report(
                        base,
                        ManifestIssueCode.WRONG_TYPE,
                        "web_accessible_resources entry must be a string or object",
                    )
                }
            }
            (root["sandbox"] as? JsonObject)?.let { sandbox ->
                val pages = sandbox["pages"] as? JsonArray ?: return@let
                pages.forEachIndexed { index, page ->
                    val primitive = page as? JsonPrimitive
                    if (primitive == null || primitive is JsonNull || !primitive.isString) {
                        report(
                            "$.sandbox.pages[$index]",
                            ManifestIssueCode.WRONG_TYPE,
                            "sandbox page must be a string",
                        )
                    } else {
                        validateResourcePath(primitive.content, "$.sandbox.pages[$index]")
                    }
                }
            }
            (root["chrome_url_overrides"] as? JsonObject)?.forEach { (page, element) ->
                val primitive = element as? JsonPrimitive
                if (primitive == null || primitive is JsonNull || !primitive.isString) {
                    report(
                        "$.chrome_url_overrides.$page",
                        ManifestIssueCode.WRONG_TYPE,
                        "URL override must be a string resource path",
                    )
                } else {
                    validateResourcePath(primitive.content, "$.chrome_url_overrides.$page")
                }
            }
        }

        private fun validateOptionalResourcePath(
            obj: JsonObject,
            key: String,
            path: String,
            allowRootRelative: Boolean = false,
        ) {
            if (key !in obj) return
            val primitive = obj[key] as? JsonPrimitive
            if (primitive == null || primitive is JsonNull || !primitive.isString) {
                report(path, ManifestIssueCode.WRONG_TYPE, "$key must be a string resource path")
                return
            }
            validateResourcePath(primitive.content, path, allowRootRelative = allowRootRelative)
        }

        private fun validateIconMap(element: JsonElement?, path: String) {
            if (element == null) return
            if (element is JsonPrimitive) {
                if (element is JsonNull || !element.isString) {
                    report(path, ManifestIssueCode.WRONG_TYPE, "default_icon must be a path or size map")
                } else {
                    validateResourcePath(element.content, path)
                }
                return
            }
            if (element !is JsonObject) {
                report(path, ManifestIssueCode.WRONG_TYPE, "default_icon must be an object")
                return
            }
            for ((size, value) in element) {
                val primitive = value as? JsonPrimitive
                if (primitive == null || primitive is JsonNull || !primitive.isString) {
                    report("$path.$size", ManifestIssueCode.WRONG_TYPE, "icon path must be a string")
                } else {
                    validateResourcePath(primitive.content, "$path.$size")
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

        private fun readKey(root: JsonObject): String? {
            if ("key" !in root) return null
            val path = "$.key"
            val key = readRequiredString(root, "key", path) ?: return null
            if (!derPublicKeyValid(key)) {
                report(path, ManifestIssueCode.INVALID_VALUE, "key must encode a supported DER public key")
                return null
            }
            return key
        }

        private fun derPublicKeyValid(key: String): Boolean {
            if (key.isEmpty() || key.length > METADATA_MAX_CHARS) return false
            return try {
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
                        report(
                            "$.icons",
                            ManifestIssueCode.INVALID_VALUE,
                            "icons require numeric pixel keys and string paths",
                        )
                    } else if (validateResourcePath(resource, "$.icons.$size")) {
                        put(pixels, resource)
                    }
                }
            }
        }

        private fun readPermissions(
            root: JsonObject,
            key: String,
            path: String,
        ): List<String> {
            val values = readStringList(root, key, path) ?: return emptyList()
            values.forEachIndexed { index, value ->
                val itemPath = "$path[$index]"
                if (value.isEmpty() ||
                    value.length > limits.maxResourcePathChars ||
                    value.any { it.isWhitespace() || it.isISOControl() }
                ) {
                    report(itemPath, ManifestIssueCode.INVALID_VALUE, "permission must be a non-empty name")
                    return@forEachIndexed
                }
                val support = when {
                    value in InstallManifestParser.EXECUTABLE_PERMISSIONS -> ManifestSupport.SUPPORTED
                    value in KNOWN_CHROME_PERMISSIONS -> ManifestSupport.UNSUPPORTED
                    else -> ManifestSupport.UNKNOWN
                }
                if (support != ManifestSupport.SUPPORTED) {
                    addUnsupported(
                        itemPath,
                        "permission:$value",
                        supportDetail(support, "permission '$value'"),
                        support,
                    )
                }
            }
            return values
        }

        private fun readHostPermissions(
            root: JsonObject,
            key: String,
            path: String,
        ): List<String> {
            val values = readStringList(root, key, path) ?: return emptyList()
            values.forEachIndexed { index, value ->
                val itemPath = "$path[$index]"
                when (val result = classifyPattern(value)) {
                    is PatternResult.Supported -> addUnsupported(
                        itemPath,
                        "host_permission:$value",
                        "valid host permission pattern, but CEM does not implement host permission grants",
                    )
                    is PatternResult.Unsupported -> addUnsupported(
                        itemPath,
                        "host_permission:$value",
                        result.reason,
                    )
                    is PatternResult.Invalid -> report(
                        itemPath,
                        ManifestIssueCode.INVALID_MATCH_PATTERN,
                        "${result.code.name.lowercase()}: ${result.message}",
                    )
                }
            }
            return values
        }

        private fun readContentScripts(root: JsonObject): List<InstallContentScript> {
            val element = root["content_scripts"] ?: return emptyList()
            if (element !is JsonArray) {
                report("$.content_scripts", ManifestIssueCode.WRONG_TYPE, "content_scripts must be an array")
                return emptyList()
            }
            if (element.size > limits.maxContentScripts) {
                report(
                    "$.content_scripts",
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "content_scripts has ${element.size} entries; limit is ${limits.maxContentScripts}",
                )
                return emptyList()
            }

            val scripts = mutableListOf<InstallContentScript>()
            element.forEachIndexed { index, item ->
                if (item !is JsonObject) {
                    report(
                        "$.content_scripts[$index]",
                        ManifestIssueCode.WRONG_TYPE,
                        "content script entry must be an object",
                    )
                } else {
                    scripts += parseContentScript(index, item)
                }
            }
            return scripts
        }

        private fun parseContentScript(index: Int, obj: JsonObject): InstallContentScript {
            val path = "$.content_scripts[$index]"
            val issueCountBefore = issues.size
            val features = mutableListOf<ManifestFeature>()

            for (key in obj.keys) {
                when (key) {
                    in SUPPORTED_CONTENT_SCRIPT -> Unit
                    // Handled below with value semantics so that default-equivalent
                    // values (e.g. match_about_blank=false) do not block execution.
                    in KNOWN_UNSUPPORTED_CONTENT_SCRIPT -> Unit
                    else -> features += ManifestFeature(
                        "$path.$key",
                        "content_script:$key",
                        ManifestSupport.UNKNOWN,
                        "content script field '$key' is not recognised by CEM and is never executed",
                    )
                }
            }

            val matches = readContentMatches(
                obj,
                "matches",
                "$path.matches",
                required = true,
                features,
            )
            val excludeMatches = readContentMatches(
                obj,
                "exclude_matches",
                "$path.exclude_matches",
                required = false,
                features,
            )
            val js = readJs(obj, "$path.js")
            val css = readCss(obj, "$path.css", features)
            val runAt = readRunAt(obj, "$path.run_at")
            readWorld(obj, "$path.world", features)
            val allFrames = readBoolean(obj, "all_frames", "$path.all_frames") ?: false
            readGlobList(obj, "include_globs", "$path.include_globs", features)
            readGlobList(obj, "exclude_globs", "$path.exclude_globs", features)
            readScopeFlag(obj, "match_about_blank", "$path.match_about_blank", features)
            readScopeFlag(
                obj,
                "match_origin_as_fallback",
                "$path.match_origin_as_fallback",
                features,
            )

            if (js.isEmpty() && css.isEmpty()) {
                report(
                    "$path.js",
                    ManifestIssueCode.MISSING_FIELD,
                    "content script must declare at least one js or css resource",
                )
            }

            val executable = if (issues.size == issueCountBefore &&
                features.isEmpty() &&
                matches.isNotEmpty() &&
                js.isNotEmpty()
            ) {
                ContentScript(
                    matches = matches,
                    excludeMatches = excludeMatches,
                    js = js,
                    runAt = runAt,
                    world = World.ISOLATED,
                    allFrames = allFrames,
                )
            } else {
                null
            }

            return InstallContentScript(index, path, executable, features.toList())
        }

        private fun readContentMatches(
            obj: JsonObject,
            key: String,
            path: String,
            required: Boolean,
            features: MutableList<ManifestFeature>,
        ): List<MatchPattern> {
            val element = obj[key]
            if (element == null) {
                if (required) report(path, ManifestIssueCode.MISSING_FIELD, "$key is required")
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
                when (val result = classifyPattern(primitive.content)) {
                    is PatternResult.Supported -> patterns += result.pattern
                    is PatternResult.Unsupported -> features += ManifestFeature(
                        itemPath,
                        "match:$key",
                        ManifestSupport.UNSUPPORTED,
                        result.reason,
                    )
                    is PatternResult.Invalid -> report(
                        itemPath,
                        ManifestIssueCode.INVALID_MATCH_PATTERN,
                        "${result.code.name.lowercase()}: ${result.message}",
                    )
                }
            }
            return patterns
        }

        private fun readJs(obj: JsonObject, path: String): List<String> {
            val element = obj["js"] ?: return emptyList()
            if (element !is JsonArray) {
                report(path, ManifestIssueCode.WRONG_TYPE, "js must be an array")
                return emptyList()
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

        private fun readCss(
            obj: JsonObject,
            path: String,
            features: MutableList<ManifestFeature>,
        ): List<String> {
            val element = obj["css"] ?: return emptyList()
            if (element !is JsonArray) {
                report(path, ManifestIssueCode.WRONG_TYPE, "css must be an array")
                return emptyList()
            }
            if (element.size > limits.maxJsFiles) {
                report(
                    path,
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "css has ${element.size} entries; limit is ${limits.maxJsFiles}",
                )
            }

            val resources = mutableListOf<String>()
            element.forEachIndexed { index, item ->
                val itemPath = "$path[$index]"
                val primitive = item as? JsonPrimitive
                if (primitive == null || primitive is JsonNull || !primitive.isString) {
                    report(itemPath, ManifestIssueCode.WRONG_TYPE, "stylesheet path must be a string")
                    return@forEachIndexed
                }
                if (validateResourcePath(primitive.content, itemPath)) {
                    resources += primitive.content
                }
            }
            if (resources.isNotEmpty()) {
                features += ManifestFeature(
                    path,
                    "content_script:css",
                    ManifestSupport.UNSUPPORTED,
                    "CSS injection is not implemented, so the whole content script is not executed",
                )
            }
            return resources
        }

        private fun readGlobList(
            obj: JsonObject,
            key: String,
            path: String,
            features: MutableList<ManifestFeature>,
        ) {
            val element = obj[key] ?: return
            if (element !is JsonArray) {
                report(path, ManifestIssueCode.WRONG_TYPE, "$key must be an array")
                return
            }
            if (element.size > limits.maxPatternsPerList) {
                report(
                    path,
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "$key has ${element.size} entries; limit is ${limits.maxPatternsPerList}",
                )
            }
            var hasEffect = false
            element.forEachIndexed { index, item ->
                val itemPath = "$path[$index]"
                val primitive = item as? JsonPrimitive
                if (primitive == null || primitive is JsonNull || !primitive.isString) {
                    report(itemPath, ManifestIssueCode.WRONG_TYPE, "glob must be a string")
                } else {
                    if (primitive.content.isNotEmpty()) hasEffect = true
                    if (primitive.content.length > limits.maxMatchPatternChars ||
                        primitive.content.any { it.isISOControl() }
                    ) {
                        report(itemPath, ManifestIssueCode.INVALID_VALUE, "glob is not a valid bounded string")
                    }
                }
            }
            if (hasEffect) {
                features += ManifestFeature(
                    path,
                    "content_script:$key",
                    ManifestSupport.UNSUPPORTED,
                    "glob matching is not implemented, so the whole content script is not executed",
                )
            }
        }

        private fun readScopeFlag(
            obj: JsonObject,
            key: String,
            path: String,
            features: MutableList<ManifestFeature>,
        ) {
            val value = readBoolean(obj, key, path) ?: return
            if (value) {
                features += ManifestFeature(
                    path,
                    "content_script:$key",
                    ManifestSupport.UNSUPPORTED,
                    "$key=true changes injection scope and is not implemented by CEM",
                )
            }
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

        private fun readWorld(
            obj: JsonObject,
            path: String,
            features: MutableList<ManifestFeature>,
        ): World {
            val element = obj["world"] ?: return World.ISOLATED
            val primitive = element as? JsonPrimitive
            if (primitive == null || primitive is JsonNull || !primitive.isString) {
                report(path, ManifestIssueCode.WRONG_TYPE, "world must be a string")
                return World.ISOLATED
            }
            return when (primitive.content) {
                "ISOLATED" -> World.ISOLATED
                "MAIN" -> {
                    features += ManifestFeature(
                        path,
                        "content_script:world",
                        ManifestSupport.UNSUPPORTED,
                        "world MAIN is not implemented, so the whole content script is not executed",
                    )
                    World.ISOLATED
                }
                else -> {
                    report(path, ManifestIssueCode.INVALID_VALUE, "world must be ISOLATED or MAIN")
                    World.ISOLATED
                }
            }
        }

        private fun readStringList(
            root: JsonObject,
            key: String,
            path: String,
        ): List<String>? {
            val element = root[key] ?: return null
            if (element !is JsonArray) {
                report(path, ManifestIssueCode.WRONG_TYPE, "$key must be an array")
                return null
            }
            if (element.size > limits.maxPatternsPerList) {
                report(
                    path,
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "$key has ${element.size} entries; limit is ${limits.maxPatternsPerList}",
                )
                return emptyList()
            }
            val values = mutableListOf<String>()
            element.forEachIndexed { index, item ->
                val itemPath = "$path[$index]"
                val primitive = item as? JsonPrimitive
                if (primitive == null || primitive is JsonNull || !primitive.isString) {
                    report(itemPath, ManifestIssueCode.WRONG_TYPE, "$key entry must be a string")
                    return@forEachIndexed
                }
                values += primitive.content
            }
            return values
        }

        private fun readBoolean(obj: JsonObject, key: String, path: String): Boolean? {
            val element = obj[key] ?: return null
            val primitive = element as? JsonPrimitive
            if (primitive == null || primitive is JsonNull || primitive.isString) {
                report(path, ManifestIssueCode.WRONG_TYPE, "$key must be a boolean")
                return null
            }
            val value = primitive.booleanOrNull
            if (value == null) {
                report(path, ManifestIssueCode.WRONG_TYPE, "$key must be a boolean")
                return null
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

        private fun validateResourcePath(
            raw: String,
            path: String,
            allowWildcard: Boolean = false,
            allowRootRelative: Boolean = false,
        ): Boolean {
            // Some Chromium manifest values are URLs relative to the extension root.
            val resource = if (allowRootRelative) raw.removePrefix("/") else raw
            val failure = resourcePathFailure(resource, allowWildcard)
            if (failure != null) {
                report(path, failure.code, failure.message)
                return false
            }
            return true
        }

        private fun resourcePathFailure(raw: String, allowWildcard: Boolean): ResourcePathFailure? {
            if (raw.isEmpty()) {
                return ResourcePathFailure(
                    ManifestIssueCode.INVALID_RESOURCE_PATH,
                    "resource path must not be empty",
                )
            }
            if (raw.length > limits.maxResourcePathChars) {
                return ResourcePathFailure(
                    ManifestIssueCode.LIMIT_EXCEEDED,
                    "resource path is ${raw.length} characters; limit is ${limits.maxResourcePathChars}",
                )
            }
            if (raw.any { it.isWhitespace() || it.isISOControl() }) {
                return ResourcePathFailure(
                    ManifestIssueCode.INVALID_RESOURCE_PATH,
                    "resource path must not contain whitespace or control characters",
                )
            }
            if (!allowWildcard && '*' in raw) {
                return ResourcePathFailure(
                    ManifestIssueCode.INVALID_RESOURCE_PATH,
                    "this resource reference must name a concrete file, not a wildcard",
                )
            }
            if (raw.startsWith('/') || raw.startsWith('\\') || raw.contains('\\')) {
                return ResourcePathFailure(
                    ManifestIssueCode.INVALID_RESOURCE_PATH,
                    "resource path must be relative and must use '/' separators",
                )
            }
            if (raw.contains(':') || raw.contains('?') || raw.contains('#')) {
                return ResourcePathFailure(
                    ManifestIssueCode.INVALID_RESOURCE_PATH,
                    "resource path must not contain a scheme, query or fragment",
                )
            }
            val segments = raw.split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
                return ResourcePathFailure(
                    ManifestIssueCode.INVALID_RESOURCE_PATH,
                    "resource path must not contain empty, '.' or '..' segments",
                )
            }
            return null
        }

        private fun classifyPattern(source: String): PatternResult {
            val maxChars = limits.maxMatchPatternChars
            if (source.isEmpty()) {
                return PatternResult.Invalid(MatchPatternErrorCode.EMPTY, "match pattern is empty")
            }
            if (source.length > maxChars) {
                return PatternResult.Invalid(
                    MatchPatternErrorCode.TOO_LONG,
                    "match pattern is ${source.length} characters; limit is $maxChars",
                )
            }
            if (source.any { it.isWhitespace() || it.isISOControl() }) {
                return PatternResult.Invalid(
                    MatchPatternErrorCode.WHITESPACE,
                    "match pattern must not contain whitespace or control characters",
                )
            }
            if (source == "<all_urls>") {
                return PatternResult.Unsupported(
                    "<all_urls> is valid MV3 but is not supported by CEM; list explicit http/https patterns",
                )
            }
            if (source.lowercase().startsWith("urn:")) {
                return PatternResult.Unsupported("the urn scheme is valid Chrome syntax but is not supported by CEM")
            }
            val schemeEnd = source.indexOf("://")
            if (schemeEnd <= 0) {
                return PatternResult.Invalid(
                    MatchPatternErrorCode.MALFORMED,
                    "match pattern must start with <scheme>://",
                )
            }
            val scheme = source.substring(0, schemeEnd).lowercase()
            if (scheme in UNSUPPORTED_MATCH_SCHEMES) {
                return PatternResult.Unsupported(
                    "scheme '$scheme' is valid Chrome syntax but is not supported by CEM",
                )
            }
            if (scheme !in SUPPORTED_MATCH_SCHEMES) {
                return PatternResult.Invalid(
                    MatchPatternErrorCode.UNSUPPORTED_SCHEME,
                    "scheme '$scheme' is not a Chrome match pattern scheme",
                )
            }
            return try {
                PatternResult.Supported(MatchPattern.parse(source, maxChars))
            } catch (exception: InvalidMatchPatternException) {
                PatternResult.Invalid(
                    exception.code,
                    exception.message ?: "invalid match pattern",
                )
            }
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

        private fun addUnsupported(
            path: String,
            name: String,
            detail: String,
            support: ManifestSupport = ManifestSupport.UNSUPPORTED,
        ) {
            unsupported += ManifestFeature(path, name, support, detail)
        }

        private fun supportDetail(support: ManifestSupport, subject: String): String = when (support) {
            ManifestSupport.SUPPORTED -> "$subject is supported"
            ManifestSupport.UNSUPPORTED ->
                "$subject is a valid Chrome declaration but is not implemented by CEM"
            ManifestSupport.UNKNOWN ->
                "$subject is not recognised by CEM and is never executable"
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

    private fun rejected(
        path: String,
        code: ManifestIssueCode,
        message: String,
    ): InstallManifestParseResult = InstallManifestParseResult.Rejected(
        listOf(ManifestIssue(path, code, message)),
    )
}
