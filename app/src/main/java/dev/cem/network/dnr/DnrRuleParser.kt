package dev.cem.network.dnr

import java.net.URI
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Strict parser for declarativeNetRequest ruleset JSON.
 *
 * Supported input is a JSON array of rules. Every field outside the implemented subset is
 * reported as [DnrIssueCode.UNSUPPORTED_FIELD] or [DnrIssueCode.UNKNOWN_FIELD]; nothing is
 * silently ignored. Duplicate JSON keys, excessive nesting and oversized input are rejected
 * before the tree parser runs.
 */
object DnrRuleParser {
    private val json = Json {
        isLenient = false
        allowTrailingComma = false
        allowComments = false
        allowSpecialFloatingPointValues = false
    }

    private val RULE_FIELDS = setOf("id", "priority", "action", "condition")
    private val ACTION_FIELDS = setOf("type", "redirect", "requestHeaders", "responseHeaders")
    private val REDIRECT_FIELDS = setOf("url")
    private val KNOWN_UNSUPPORTED_REDIRECT_FIELDS = setOf("extensionPath", "transform", "regexSubstitution")
    private val HEADER_FIELDS = setOf("header", "operation", "value")
    private val KNOWN_UNSUPPORTED_HEADER_FIELDS = setOf("excludedValues")
    private val CONDITION_FIELDS = setOf(
        "urlFilter",
        "regexFilter",
        "isUrlFilterCaseSensitive",
        "initiatorDomains",
        "excludedInitiatorDomains",
        "requestDomains",
        "excludedRequestDomains",
        "resourceTypes",
        "excludedResourceTypes",
        "tabIds",
        "excludedTabIds",
    )
    private val KNOWN_UNSUPPORTED_CONDITION_FIELDS = setOf(
        "domainType",
        "requestMethods",
        "excludedRequestMethods",
        "responseHeaders",
        "excludedResponseHeaders",
        "topDomains",
        "excludedTopDomains",
        "domains",
        "excludedDomains",
    )

    /** Request headers that Chrome permits `append` on. Compared after ASCII lowercasing. */
    private val REQUEST_APPEND_ALLOWLIST = setOf(
        "accept",
        "accept-encoding",
        "accept-language",
        "access-control-request-headers",
        "cache-control",
        "connection",
        "content-language",
        "cookie",
        "forwarded",
        "if-match",
        "if-none-match",
        "keep-alive",
        "range",
        "te",
        "trailer",
        "transfer-encoding",
        "upgrade",
        "user-agent",
        "via",
        "want-digest",
        "x-forwarded-for",
    )

    fun parse(
        text: String,
        key: RulesetKey,
        limits: DnrLimits = DnrLimits.DEFAULT,
    ): DnrRulesetResult {
        keyIssue(key)?.let { return DnrRulesetResult.Rejected(listOf(it)) }

        if (text.length > limits.maxRuleJsonChars) {
            return rejected(
                "$",
                DnrIssueCode.LIMIT_EXCEEDED,
                "ruleset JSON is ${text.length} characters; limit is ${limits.maxRuleJsonChars}",
            )
        }
        when (val scan = DnrJsonGuard.scan(text, limits.maxJsonDepth)) {
            is DnrJsonGuard.Result.Failed ->
                return rejected("$", scan.code, "ruleset JSON rejected: ${scan.message}")
            DnrJsonGuard.Result.Ok -> Unit
        }

        val root = try {
            json.parseToJsonElement(text)
        } catch (exception: SerializationException) {
            return rejected("$", DnrIssueCode.INVALID_JSON, "ruleset is not valid JSON: ${exception.message}")
        } catch (exception: IllegalArgumentException) {
            return rejected("$", DnrIssueCode.INVALID_JSON, "ruleset is not valid JSON: ${exception.message}")
        }

        if (root !is JsonArray) {
            return rejected("$", DnrIssueCode.WRONG_TYPE, "ruleset root must be a JSON array")
        }
        if (root.size > limits.maxRulesPerRuleset) {
            return rejected(
                "$",
                DnrIssueCode.LIMIT_EXCEEDED,
                "ruleset has ${root.size} rules; limit is ${limits.maxRulesPerRuleset}",
            )
        }

        val validator = Validator(key, limits)
        val rules = ArrayList<DnrRule>(root.size)
        root.forEachIndexed { index, element ->
            validator.parseRule(element, "\$[$index]")?.let(rules::add)
        }
        return if (validator.issues.isEmpty()) {
            DnrRulesetResult.Accepted(ValidatedRuleset(key, rules))
        } else {
            DnrRulesetResult.Rejected(validator.issues.toList())
        }
    }

    fun parseOrThrow(
        text: String,
        key: RulesetKey,
        limits: DnrLimits = DnrLimits.DEFAULT,
    ): ValidatedRuleset = when (val result = parse(text, key, limits)) {
        is DnrRulesetResult.Accepted -> result.ruleset
        is DnrRulesetResult.Rejected -> throw DnrValidationException(result.issues)
    }

    private fun keyIssue(key: RulesetKey): DnrIssue? {
        if (key.extensionId.isBlank() || key.extensionId.length > 256 || key.extensionId.any {
                it.isWhitespace() || it.isISOControl()
            }
        ) {
            return DnrIssue("$.extensionId", DnrIssueCode.INVALID_KEY, "extensionId must be a non-blank identifier")
        }
        return when (key.source) {
            RulesetSource.STATIC -> if (key.rulesetId.isNullOrBlank()) {
                DnrIssue("$.rulesetId", DnrIssueCode.INVALID_KEY, "static rulesets require a rulesetId")
            } else {
                null
            }
            RulesetSource.DYNAMIC, RulesetSource.SESSION -> if (key.rulesetId != null) {
                DnrIssue("$.rulesetId", DnrIssueCode.INVALID_KEY, "dynamic/session rulesets must not set rulesetId")
            } else {
                null
            }
        }
    }

    private fun rejected(path: String, code: DnrIssueCode, message: String): DnrRulesetResult.Rejected =
        DnrRulesetResult.Rejected(listOf(DnrIssue(path, code, message)))

    private class Validator(
        private val key: RulesetKey,
        private val limits: DnrLimits,
    ) {
        val issues = mutableListOf<DnrIssue>()
        private val seenRuleIds = HashSet<Int>()

        fun parseRule(element: JsonElement, path: String): DnrRule? {
            if (element !is JsonObject) {
                report(path, DnrIssueCode.WRONG_TYPE, "rule must be a JSON object")
                return null
            }
            checkFields(element, path, RULE_FIELDS, emptySet())

            val id = readRequiredInt(element, "id", child(path, "id"), 1)
            if (id != null && !seenRuleIds.add(id)) {
                report(child(path, "id"), DnrIssueCode.DUPLICATE_RULE_ID, "duplicate rule id $id")
                return null
            }
            val priority = if ("priority" in element) {
                readRequiredInt(element, "priority", child(path, "priority"), 1)
            } else {
                1
            }

            val actionElement = element["action"]
            val action = when {
                actionElement == null -> {
                    report(child(path, "action"), DnrIssueCode.MISSING_FIELD, "action is required")
                    null
                }
                actionElement !is JsonObject -> {
                    report(child(path, "action"), DnrIssueCode.WRONG_TYPE, "action must be an object")
                    null
                }
                else -> parseAction(actionElement, child(path, "action"))
            }

            val conditionElement = element["condition"]
            val condition = when {
                conditionElement == null -> {
                    report(child(path, "condition"), DnrIssueCode.MISSING_FIELD, "condition is required")
                    null
                }
                conditionElement !is JsonObject -> {
                    report(child(path, "condition"), DnrIssueCode.WRONG_TYPE, "condition must be an object")
                    null
                }
                action == null -> null
                else -> parseCondition(conditionElement, child(path, "condition"), action)
            }

            if (id == null || priority == null || action == null || condition == null) return null
            return DnrRule(id = id, priority = priority, action = action, condition = condition)
        }

        private fun parseAction(element: JsonObject, path: String): DnrAction? {
            checkFields(element, path, ACTION_FIELDS, emptySet())
            val type = readRequiredString(element, "type", child(path, "type"), 64) ?: return null
            val hasRedirect = "redirect" in element
            val hasRequestHeaders = "requestHeaders" in element
            val hasResponseHeaders = "responseHeaders" in element

            fun rejectExtraFields(allowedRedirect: Boolean, allowedHeaders: Boolean): Boolean {
                var valid = true
                if (hasRedirect && !allowedRedirect) {
                    report(child(path, "redirect"), DnrIssueCode.INVALID_VALUE, "redirect is only valid for the redirect action")
                    valid = false
                }
                if ((hasRequestHeaders || hasResponseHeaders) && !allowedHeaders) {
                    report(path, DnrIssueCode.INVALID_VALUE, "header lists are only valid for the modifyHeaders action")
                    valid = false
                }
                return valid
            }

            return when (type) {
                "block" -> if (rejectExtraFields(allowedRedirect = false, allowedHeaders = false)) {
                    DnrAction.Block
                } else {
                    null
                }
                "allow" -> if (rejectExtraFields(allowedRedirect = false, allowedHeaders = false)) {
                    DnrAction.Allow
                } else {
                    null
                }
                "allowAllRequests" -> if (rejectExtraFields(allowedRedirect = false, allowedHeaders = false)) {
                    DnrAction.AllowAllRequests
                } else {
                    null
                }
                "upgradeScheme" -> if (rejectExtraFields(allowedRedirect = false, allowedHeaders = false)) {
                    DnrAction.UpgradeScheme
                } else {
                    null
                }
                "redirect" -> {
                    if (!rejectExtraFields(allowedRedirect = true, allowedHeaders = false)) return null
                    val redirect = element["redirect"]
                    if (redirect == null) {
                        report(child(path, "redirect"), DnrIssueCode.MISSING_FIELD, "redirect action requires a redirect object")
                        return null
                    }
                    if (redirect !is JsonObject) {
                        report(child(path, "redirect"), DnrIssueCode.WRONG_TYPE, "redirect must be an object")
                        return null
                    }
                    parseRedirect(redirect, child(path, "redirect"))?.let { DnrAction.Redirect(it) }
                }
                "modifyHeaders" -> {
                    if (!rejectExtraFields(allowedRedirect = false, allowedHeaders = true)) return null
                    if (!hasRequestHeaders && !hasResponseHeaders) {
                        report(path, DnrIssueCode.MISSING_FIELD, "modifyHeaders requires requestHeaders or responseHeaders")
                        return null
                    }
                    val requestHeaders = if (hasRequestHeaders) {
                        parseHeaderList(element, "requestHeaders", child(path, "requestHeaders"), isRequest = true)
                            ?: return null
                    } else {
                        emptyList()
                    }
                    val responseHeaders = if (hasResponseHeaders) {
                        parseHeaderList(element, "responseHeaders", child(path, "responseHeaders"), isRequest = false)
                            ?: return null
                    } else {
                        emptyList()
                    }
                    if (requestHeaders.isEmpty() && responseHeaders.isEmpty()) {
                        report(path, DnrIssueCode.INVALID_VALUE, "modifyHeaders must modify at least one header")
                        return null
                    }
                    DnrAction.ModifyHeaders(requestHeaders, responseHeaders)
                }
                else -> {
                    report(child(path, "type"), DnrIssueCode.UNSUPPORTED_VALUE, "unsupported action type '$type'")
                    null
                }
            }
        }

        private fun parseRedirect(element: JsonObject, path: String): String? {
            checkFields(element, path, REDIRECT_FIELDS, KNOWN_UNSUPPORTED_REDIRECT_FIELDS)
            val url = readRequiredString(element, "url", child(path, "url"), limits.maxRedirectUrlChars) ?: return null
            if (url.any { it.isISOControl() }) {
                report(child(path, "url"), DnrIssueCode.INVALID_REDIRECT, "redirect URL must not contain control characters")
                return null
            }
            val uri = try {
                URI(url)
            } catch (_: Exception) {
                null
            }
            val scheme = uri?.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                report(
                    child(path, "url"),
                    DnrIssueCode.INVALID_REDIRECT,
                    "redirect URL must use http or https; javascript and extension URLs are not supported",
                )
                return null
            }
            if (uri == null || uri.host.isNullOrEmpty()) {
                report(child(path, "url"), DnrIssueCode.INVALID_REDIRECT, "redirect URL must contain a host")
                return null
            }
            return url
        }

        private fun parseHeaderList(
            element: JsonObject,
            key: String,
            path: String,
            isRequest: Boolean,
        ): List<HeaderOperation>? {
            val list = element[key]
            if (list == null) return emptyList()
            if (list !is JsonArray) {
                report(path, DnrIssueCode.WRONG_TYPE, "$key must be an array")
                return null
            }
            if (list.size > limits.maxHeaderOperations) {
                report(
                    path,
                    DnrIssueCode.LIMIT_EXCEEDED,
                    "$key has ${list.size} entries; limit is ${limits.maxHeaderOperations}",
                )
                return null
            }
            val operations = ArrayList<HeaderOperation>(list.size)
            val seenHeaders = HashSet<String>()
            var valid = true
            list.forEachIndexed { index, item ->
                val itemPath = "$path[$index]"
                if (item !is JsonObject) {
                    report(itemPath, DnrIssueCode.WRONG_TYPE, "header operation must be an object")
                    valid = false
                    return@forEachIndexed
                }
                checkFields(item, itemPath, HEADER_FIELDS, KNOWN_UNSUPPORTED_HEADER_FIELDS)

                val rawHeader = readRequiredString(item, "header", child(itemPath, "header"), limits.maxHeaderNameChars)
                val header = rawHeader?.let { normalizeHeaderName(it) }
                if (rawHeader != null && header == null) {
                    report(
                        child(itemPath, "header"),
                        DnrIssueCode.INVALID_HEADER,
                        "header must be an HTTP token without ':'",
                    )
                    valid = false
                }
                val operationName = readRequiredString(item, "operation", child(itemPath, "operation"), 16)
                val operation = operationName?.let { HeaderOperationType.fromWireName(it) }
                if (operationName != null && operation == null) {
                    report(
                        child(itemPath, "operation"),
                        DnrIssueCode.UNSUPPORTED_VALUE,
                        "operation must be set, append or remove",
                    )
                    valid = false
                }
                val valueElement = item["value"]
                val valuePrimitive = valueElement as? JsonPrimitive
                val value = when {
                    valueElement == null -> null
                    valuePrimitive == null || !valuePrimitive.isString -> {
                        report(child(itemPath, "value"), DnrIssueCode.WRONG_TYPE, "value must be a string")
                        valid = false
                        null
                    }
                    valuePrimitive.content.length > limits.maxHeaderValueChars -> {
                        report(child(itemPath, "value"), DnrIssueCode.LIMIT_EXCEEDED, "value is too long")
                        valid = false
                        null
                    }
                    valuePrimitive.content.any { it == '\r' || it == '\n' || it == '\u0000' } -> {
                        report(child(itemPath, "value"), DnrIssueCode.INVALID_HEADER, "value contains a forbidden control character")
                        valid = false
                        null
                    }
                    else -> valuePrimitive.content
                }

                if (header != null && operation != null) {
                    when (operation) {
                        HeaderOperationType.REMOVE -> if (valueElement != null) {
                            report(child(itemPath, "value"), DnrIssueCode.INVALID_HEADER, "remove must not carry a value")
                            valid = false
                        }
                        HeaderOperationType.SET, HeaderOperationType.APPEND -> if (value == null && valueElement == null) {
                            report(child(itemPath, "value"), DnrIssueCode.MISSING_FIELD, "${operation.wireName} requires a value")
                            valid = false
                        }
                    }
                    if (operation == HeaderOperationType.APPEND && isRequest && header !in REQUEST_APPEND_ALLOWLIST) {
                        report(
                            child(itemPath, "header"),
                            DnrIssueCode.INVALID_HEADER,
                            "request header '$header' is not on Chrome's append allowlist",
                        )
                        valid = false
                    }
                    if (!seenHeaders.add(header)) {
                        report(child(itemPath, "header"), DnrIssueCode.INVALID_HEADER, "duplicate header '$header'")
                        valid = false
                    }
                }
                if (header != null && operation != null && (operation == HeaderOperationType.REMOVE || value != null)) {
                    operations.add(HeaderOperation(header, operation, value))
                }
            }
            return if (valid) operations else null
        }

        private fun parseCondition(element: JsonObject, path: String, action: DnrAction): DnrRuleCondition? {
            checkFields(element, path, CONDITION_FIELDS, KNOWN_UNSUPPORTED_CONDITION_FIELDS)

            val hasUrlFilter = "urlFilter" in element
            val hasRegexFilter = "regexFilter" in element
            if (hasUrlFilter && hasRegexFilter) {
                report(
                    path,
                    DnrIssueCode.INVALID_VALUE,
                    "urlFilter and regexFilter are mutually exclusive",
                )
                return null
            }
            val caseSensitive = if ("isUrlFilterCaseSensitive" in element) {
                readBoolean(element, "isUrlFilterCaseSensitive", child(path, "isUrlFilterCaseSensitive"))
                    ?: return null
            } else {
                false
            }

            val matcher = when {
                hasUrlFilter -> {
                    val source = readRequiredString(
                        element,
                        "urlFilter",
                        child(path, "urlFilter"),
                        limits.maxUrlFilterChars,
                    ) ?: return null
                    try {
                        DnrUrlMatcherFactory.urlFilter(source, caseSensitive, limits)
                    } catch (exception: DnrMatcherException) {
                        report(child(path, "urlFilter"), exception.code, exception.message ?: "invalid urlFilter")
                        return null
                    }
                }
                hasRegexFilter -> {
                    val source = readRequiredString(
                        element,
                        "regexFilter",
                        child(path, "regexFilter"),
                        limits.maxRegexFilterChars,
                    ) ?: return null
                    try {
                        DnrUrlMatcherFactory.regexFilter(source, caseSensitive, limits)
                    } catch (exception: DnrMatcherException) {
                        report(child(path, "regexFilter"), exception.code, exception.message ?: "invalid regexFilter")
                        return null
                    }
                }
                else -> MatchAllUrlMatcher
            }

            val requestDomains = readDomains(
                element,
                "requestDomains",
                child(path, "requestDomains"),
                requireNonEmpty = true,
            ) ?: return null
            val excludedRequestDomains = readDomains(
                element,
                "excludedRequestDomains",
                child(path, "excludedRequestDomains"),
                requireNonEmpty = false,
            ) ?: return null
            val initiatorDomains = readDomains(
                element,
                "initiatorDomains",
                child(path, "initiatorDomains"),
                requireNonEmpty = true,
            ) ?: return null
            val excludedInitiatorDomains = readDomains(
                element,
                "excludedInitiatorDomains",
                child(path, "excludedInitiatorDomains"),
                requireNonEmpty = false,
            ) ?: return null

            val includedTypes = readResourceTypes(element, "resourceTypes", child(path, "resourceTypes"))
                ?: return null
            val excludedTypes = readResourceTypes(
                element,
                "excludedResourceTypes",
                child(path, "excludedResourceTypes"),
            ) ?: return null
            if (includedTypes.present && excludedTypes.present) {
                report(
                    path,
                    DnrIssueCode.INVALID_VALUE,
                    "resourceTypes and excludedResourceTypes are mutually exclusive",
                )
                return null
            }
            val effectiveTypes = when {
                includedTypes.present -> includedTypes.values
                excludedTypes.present -> ResourceType.entries.toSet() - excludedTypes.values
                else -> ResourceType.entries.toSet() - ResourceType.MAIN_FRAME
            }
            if (effectiveTypes.isEmpty()) {
                report(path, DnrIssueCode.INVALID_RESOURCE_TYPE, "the rule cannot match any resource type")
                return null
            }
            if (action is DnrAction.AllowAllRequests) {
                if (!includedTypes.present) {
                    report(
                        path,
                        DnrIssueCode.INVALID_RESOURCE_TYPE,
                        "allowAllRequests requires an explicit resourceTypes list",
                    )
                    return null
                }
                if (!effectiveTypes.all { it == ResourceType.MAIN_FRAME || it == ResourceType.SUB_FRAME }) {
                    report(
                        path,
                        DnrIssueCode.INVALID_RESOURCE_TYPE,
                        "allowAllRequests may only target main_frame and sub_frame",
                    )
                    return null
                }
            }

            val hasTabIds = "tabIds" in element
            val hasExcludedTabIds = "excludedTabIds" in element
            if (key.source != RulesetSource.SESSION && (hasTabIds || hasExcludedTabIds)) {
                report(
                    path,
                    DnrIssueCode.TAB_ID_NOT_SESSION,
                    "tabIds and excludedTabIds are only supported for session rules",
                )
                return null
            }
            val tabIds = if (hasTabIds) {
                readIntList(element, "tabIds", child(path, "tabIds"), requireNonEmpty = true)?.toSet()
                    ?: return null
            } else {
                null
            }
            val excludedTabIds = if (hasExcludedTabIds) {
                readIntList(
                    element,
                    "excludedTabIds",
                    child(path, "excludedTabIds"),
                    requireNonEmpty = false,
                )?.toSet() ?: return null
            } else {
                emptySet()
            }

            return DnrRuleCondition(
                urlMatcher = matcher,
                requestDomains = requestDomains,
                excludedRequestDomains = excludedRequestDomains,
                initiatorDomains = initiatorDomains,
                excludedInitiatorDomains = excludedInitiatorDomains,
                resourceTypes = effectiveTypes,
                tabIds = tabIds,
                excludedTabIds = excludedTabIds,
            )
        }

        private fun readDomains(
            element: JsonObject,
            key: String,
            path: String,
            requireNonEmpty: Boolean,
        ): List<String>? {
            val list = element[key] ?: return emptyList()
            if (list !is JsonArray) {
                report(path, DnrIssueCode.WRONG_TYPE, "$key must be an array")
                return null
            }
            if (list.size > limits.maxDomainListEntries) {
                report(path, DnrIssueCode.LIMIT_EXCEEDED, "$key has ${list.size} entries; limit is ${limits.maxDomainListEntries}")
                return null
            }
            if (requireNonEmpty && list.isEmpty()) {
                report(path, DnrIssueCode.INVALID_VALUE, "$key must not be empty")
                return null
            }
            val domains = LinkedHashSet<String>()
            var valid = true
            list.forEachIndexed { index, item ->
                val itemPath = "$path[$index]"
                val primitive = item as? JsonPrimitive
                if (primitive == null || !primitive.isString) {
                    report(itemPath, DnrIssueCode.WRONG_TYPE, "domain must be a string")
                    valid = false
                    return@forEachIndexed
                }
                val domain = DnrHosts.validateDomain(primitive.content, limits)
                if (domain == null) {
                    report(itemPath, DnrIssueCode.INVALID_DOMAIN, "domain must be an ASCII DNS name without scheme, port or wildcard")
                    valid = false
                } else if (!domains.add(domain)) {
                    report(itemPath, DnrIssueCode.INVALID_VALUE, "duplicate domain '$domain'")
                    valid = false
                }
            }
            return if (valid) domains.toList() else null
        }

        private data class ParsedTypes(val present: Boolean, val values: Set<ResourceType>)

        private fun readResourceTypes(element: JsonObject, key: String, path: String): ParsedTypes? {
            val list = element[key] ?: return ParsedTypes(false, emptySet())
            if (list !is JsonArray) {
                report(path, DnrIssueCode.WRONG_TYPE, "$key must be an array")
                return null
            }
            if (list.isEmpty()) {
                report(path, DnrIssueCode.INVALID_VALUE, "$key must not be empty")
                return null
            }
            val types = LinkedHashSet<ResourceType>()
            var valid = true
            list.forEachIndexed { index, item ->
                val itemPath = "$path[$index]"
                val primitive = item as? JsonPrimitive
                if (primitive == null || !primitive.isString) {
                    report(itemPath, DnrIssueCode.WRONG_TYPE, "resource type must be a string")
                    valid = false
                    return@forEachIndexed
                }
                val type = ResourceType.fromWireName(primitive.content)
                if (type == null) {
                    report(itemPath, DnrIssueCode.INVALID_RESOURCE_TYPE, "unknown resource type '${primitive.content}'")
                    valid = false
                } else if (!types.add(type)) {
                    report(itemPath, DnrIssueCode.INVALID_VALUE, "duplicate resource type '${type.wireName}'")
                    valid = false
                }
            }
            return if (valid) ParsedTypes(true, types) else null
        }

        private fun readIntList(
            element: JsonObject,
            key: String,
            path: String,
            requireNonEmpty: Boolean,
        ): List<Int>? {
            val list = element[key] ?: return emptyList()
            if (list !is JsonArray) {
                report(path, DnrIssueCode.WRONG_TYPE, "$key must be an array")
                return null
            }
            if (list.size > limits.maxTabIds) {
                report(path, DnrIssueCode.LIMIT_EXCEEDED, "$key has ${list.size} entries; limit is ${limits.maxTabIds}")
                return null
            }
            if (requireNonEmpty && list.isEmpty()) {
                report(path, DnrIssueCode.INVALID_VALUE, "$key must not be empty")
                return null
            }
            val values = LinkedHashSet<Int>()
            var valid = true
            list.forEachIndexed { index, item ->
                val itemPath = "$path[$index]"
                val primitive = item as? JsonPrimitive
                if (primitive == null || primitive.isString) {
                    report(itemPath, DnrIssueCode.WRONG_TYPE, "tab id must be an integer")
                    valid = false
                    return@forEachIndexed
                }
                val value = primitive.intOrNull
                if (value == null || value < TAB_ID_NONE) {
                    report(itemPath, DnrIssueCode.INVALID_TAB_ID, "tab id must be an integer >= $TAB_ID_NONE")
                    valid = false
                } else if (!values.add(value)) {
                    report(itemPath, DnrIssueCode.INVALID_VALUE, "duplicate tab id $value")
                    valid = false
                }
            }
            return if (valid) values.toList() else null
        }

        private fun checkFields(
            element: JsonObject,
            path: String,
            supported: Set<String>,
            knownUnsupported: Set<String>,
        ) {
            for (key in element.keys) {
                when {
                    key in supported -> Unit
                    key in knownUnsupported -> report(
                        child(path, key),
                        DnrIssueCode.UNSUPPORTED_FIELD,
                        "field '$key' is recognised but is outside the implemented DNR subset",
                    )
                    else -> report(
                        child(path, key),
                        DnrIssueCode.UNKNOWN_FIELD,
                        "field '$key' is not part of the supported DNR subset",
                    )
                }
            }
        }

        private fun readRequiredString(
            element: JsonObject,
            key: String,
            path: String,
            maxChars: Int,
        ): String? {
            val value = element[key]
            if (value == null) {
                report(path, DnrIssueCode.MISSING_FIELD, "$key is required")
                return null
            }
            val primitive = value as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                report(path, DnrIssueCode.WRONG_TYPE, "$key must be a string")
                return null
            }
            if (primitive.content.length > maxChars) {
                report(path, DnrIssueCode.LIMIT_EXCEEDED, "$key is longer than $maxChars characters")
                return null
            }
            return primitive.content
        }

        private fun readRequiredInt(
            element: JsonObject,
            key: String,
            path: String,
            minimum: Int,
        ): Int? {
            val value = element[key]
            if (value == null) {
                report(path, DnrIssueCode.MISSING_FIELD, "$key is required")
                return null
            }
            val primitive = value as? JsonPrimitive
            if (primitive == null || primitive.isString) {
                report(path, DnrIssueCode.WRONG_TYPE, "$key must be an integer")
                return null
            }
            val number = primitive.intOrNull
            if (number == null) {
                report(path, DnrIssueCode.INVALID_VALUE, "$key must be an integer")
                return null
            }
            if (number < minimum) {
                report(path, DnrIssueCode.INVALID_VALUE, "$key must be at least $minimum")
                return null
            }
            return number
        }

        private fun readBoolean(element: JsonObject, key: String, path: String): Boolean? {
            val value = element[key] ?: return false
            val primitive = value as? JsonPrimitive
            if (primitive == null || primitive.isString) {
                report(path, DnrIssueCode.WRONG_TYPE, "$key must be a boolean")
                return null
            }
            val boolean = primitive.booleanOrNull
            if (boolean == null) {
                report(path, DnrIssueCode.INVALID_VALUE, "$key must be a boolean")
                return null
            }
            return boolean
        }

        private fun normalizeHeaderName(raw: String): String? {
            if (raw.isEmpty() || raw.any { it.isISOControl() }) return null
            val lower = asciiLowercase(raw)
            val valid = lower.all { char ->
                char in 'a'..'z' || char in '0'..'9' || char in "!#$%&'*+-.^_`|~"
            }
            return if (valid) lower else null
        }

        private fun report(path: String, code: DnrIssueCode, message: String) {
            issues.add(DnrIssue(path, code, message))
        }

        private fun child(path: String, key: String): String =
            if (path == "$") "$.$key" else "$path.$key"
    }
}

/** Duplicate-key and nesting-depth pre-scan run before the JSON tree parser. */
private object DnrJsonGuard {
    sealed interface Result {
        data object Ok : Result

        data class Failed(val code: DnrIssueCode, val message: String) : Result
    }

    private sealed interface Frame

    private class ObjectFrame(val keys: MutableSet<String>) : Frame {
        var expectingKey = true
    }

    private data object ArrayFrame : Frame

    private data class DecodedString(val value: String, val next: Int)

    private const val DELIMITERS = "[]{}:,\" \t\n\r"

    fun scan(text: String, maxDepth: Int): Result {
        if (text.isEmpty()) return Result.Failed(DnrIssueCode.INVALID_JSON, "empty JSON")
        val stack = ArrayList<Frame>()
        var depth = 0
        var index = 0
        while (index < text.length) {
            when (val char = text[index]) {
                '{' -> {
                    depth += 1
                    if (depth > maxDepth) return Result.Failed(DnrIssueCode.LIMIT_EXCEEDED, "JSON nesting exceeds $maxDepth")
                    markValueConsumed(stack)
                    stack.add(ObjectFrame(HashSet()))
                    index += 1
                }
                '[' -> {
                    depth += 1
                    if (depth > maxDepth) return Result.Failed(DnrIssueCode.LIMIT_EXCEEDED, "JSON nesting exceeds $maxDepth")
                    markValueConsumed(stack)
                    stack.add(ArrayFrame)
                    index += 1
                }
                '}' -> {
                    if (stack.lastOrNull() !is ObjectFrame) {
                        return Result.Failed(DnrIssueCode.INVALID_JSON, "unbalanced '}'")
                    }
                    stack.removeAt(stack.lastIndex)
                    depth -= 1
                    index += 1
                }
                ']' -> {
                    if (stack.lastOrNull() !== ArrayFrame) {
                        return Result.Failed(DnrIssueCode.INVALID_JSON, "unbalanced ']'")
                    }
                    stack.removeAt(stack.lastIndex)
                    depth -= 1
                    index += 1
                }
                '"' -> {
                    val decoded = readString(text, index)
                        ?: return Result.Failed(DnrIssueCode.INVALID_JSON, "malformed JSON string")
                    val top = stack.lastOrNull()
                    if (top is ObjectFrame && top.expectingKey) {
                        if (!top.keys.add(decoded.value)) {
                            return Result.Failed(DnrIssueCode.DUPLICATE_KEY, "duplicate object key '${decoded.value}'")
                        }
                        top.expectingKey = false
                    }
                    index = decoded.next
                }
                ',' -> {
                    (stack.lastOrNull() as? ObjectFrame)?.expectingKey = true
                    index += 1
                }
                ':', ' ', '\t', '\n', '\r' -> index += 1
                else -> {
                    val start = index
                    while (index < text.length && text[index] !in DELIMITERS) index += 1
                    if (index == start) {
                        return Result.Failed(DnrIssueCode.INVALID_JSON, "unexpected character '$char'")
                    }
                    markValueConsumed(stack)
                }
            }
        }
        if (stack.isNotEmpty()) return Result.Failed(DnrIssueCode.INVALID_JSON, "unbalanced JSON containers")
        return Result.Ok
    }

    private fun markValueConsumed(stack: List<Frame>) {
        (stack.lastOrNull() as? ObjectFrame)?.expectingKey = false
    }

    private fun readString(text: String, start: Int): DecodedString? {
        val builder = StringBuilder()
        var index = start + 1
        while (index < text.length) {
            val char = text[index]
            when {
                char == '"' -> return DecodedString(builder.toString(), index + 1)
                char == '\\' -> {
                    index += 1
                    if (index >= text.length) return null
                    when (val escaped = text[index]) {
                        '"' -> builder.append('"')
                        '\\' -> builder.append('\\')
                        '/' -> builder.append('/')
                        'b' -> builder.append('\b')
                        'f' -> builder.append('\u000C')
                        'n' -> builder.append('\n')
                        'r' -> builder.append('\r')
                        't' -> builder.append('\t')
                        'u' -> {
                            if (index + 4 >= text.length) return null
                            val code = text.substring(index + 1, index + 5).toIntOrNull(16) ?: return null
                            builder.append(code.toChar())
                            index += 4
                        }
                        else -> return null
                    }
                    index += 1
                }
                char.code < 0x20 -> return null
                else -> {
                    builder.append(char)
                    index += 1
                }
            }
        }
        return null
    }
}
