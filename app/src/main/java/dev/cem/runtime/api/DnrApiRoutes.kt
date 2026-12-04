package dev.cem.runtime.api

import dev.cem.network.dnr.DnrExtensionService
import dev.cem.network.dnr.DnrServiceError
import dev.cem.network.dnr.DnrServiceResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** Local rule management methods backed by the activated installation's DNR service. */
internal fun dnrApiRoutes(service: DnrExtensionService): List<ApiRoute<ExtensionApiCaller>> = listOf(
    apiRoute("declarativeNetRequest.getAvailableStaticRuleCount", null, 0..0) { caller, _ ->
        ApiResult.Value(JsonPrimitive(unwrapDnr(service.getAvailableStaticRuleCount(caller.extensionId))))
    },
    apiRoute("declarativeNetRequest.getDisabledRuleIds", null, 1..1) { caller, args ->
        val options = args.objectAt(0, "options")
        options.requireOnly("options", setOf("rulesetId"))
        val rulesetId = options.string("rulesetId", "options")
        ApiResult.Value(intArray(unwrapDnr(service.getDisabledRuleIds(caller.extensionId, rulesetId))))
    },
    apiRoute("declarativeNetRequest.getDynamicRules", null, 0..1) { caller, args ->
        val filter = args.firstOrNull()?.let(::readRuleFilter)
        val rules = unwrapDnr(service.getDynamicRulesJson(caller.extensionId))
        ApiResult.Value(rules.filteredByRuleIds(filter))
    },
    apiRoute("declarativeNetRequest.getEnabledRulesets", null, 0..0) { caller, _ ->
        ApiResult.Value(stringArray(unwrapDnr(service.getEnabledRulesets(caller.extensionId))))
    },
    apiRoute("declarativeNetRequest.getSessionRules", null, 0..1) { caller, args ->
        val filter = args.firstOrNull()?.let(::readRuleFilter)
        val rules = unwrapDnr(service.getSessionRulesJson(caller.extensionId))
        ApiResult.Value(rules.filteredByRuleIds(filter))
    },
    apiRoute("declarativeNetRequest.updateDynamicRules", null, 1..1) { caller, args ->
        val update = readRuleUpdate(args.objectAt(0, "options"), "options")
        unwrapDnr(service.updateDynamicRules(caller.extensionId, update.removeRuleIds, update.addRules))
        ApiResult.Value(JsonNull)
    },
    apiRoute("declarativeNetRequest.updateEnabledRulesets", null, 1..1) { caller, args ->
        val options = args.objectAt(0, "options")
        options.requireOnly("options", setOf("enableRulesetIds", "disableRulesetIds"))
        val enable = options.stringSetOrEmpty("enableRulesetIds", "options")
        val disable = options.stringSetOrEmpty("disableRulesetIds", "options")
        unwrapDnr(service.updateEnabledRulesets(caller.extensionId, enable, disable))
        ApiResult.Value(JsonNull)
    },
    apiRoute("declarativeNetRequest.updateSessionRules", null, 1..1) { caller, args ->
        val update = readRuleUpdate(args.objectAt(0, "options"), "options")
        unwrapDnr(service.updateSessionRules(caller.extensionId, update.removeRuleIds, update.addRules))
        ApiResult.Value(JsonNull)
    },
    apiRoute("declarativeNetRequest.updateStaticRules", null, 1..1) { caller, args ->
        val options = args.objectAt(0, "options")
        options.requireOnly("options", setOf("rulesetId", "disableRuleIds", "enableRuleIds"))
        val rulesetId = options.string("rulesetId", "options")
        val disable = options.intSetOrEmpty("disableRuleIds", "options")
        val enable = options.intSetOrEmpty("enableRuleIds", "options")
        unwrapDnr(service.updateStaticRules(caller.extensionId, rulesetId, disable, enable))
        ApiResult.Value(JsonNull)
    },
)

private data class RuleUpdate(
    val removeRuleIds: Set<Int>,
    val addRules: JsonArray,
)

private fun readRuleUpdate(options: JsonObject, what: String): RuleUpdate {
    options.requireOnly(what, setOf("removeRuleIds", "addRules"))
    val removeRuleIds = options.intSetOrEmpty("removeRuleIds", what)
    val addRules = when (val value = options["addRules"]) {
        null -> JsonArray(emptyList())
        is JsonArray -> value
        else -> throw IllegalArgumentException("$what.addRules must be an array")
    }
    return RuleUpdate(removeRuleIds, addRules)
}

private fun readRuleFilter(value: JsonElement): Set<Int>? {
    val filter = value as? JsonObject ?: throw IllegalArgumentException("filter must be an object")
    filter.requireOnly("filter", setOf("ruleIds"))
    return filter["ruleIds"]?.let { readIntSet(it, "filter.ruleIds") }
}

private fun JsonArray.filteredByRuleIds(ruleIds: Set<Int>?): JsonArray {
    if (ruleIds == null) return this
    return JsonArray(filter { rule ->
        val id = ((rule as? JsonObject)?.get("id") as? JsonPrimitive)?.numberIntOrNull()
        id != null && id in ruleIds
    })
}

private fun JsonObject.intSetOrEmpty(key: String, what: String): Set<Int> =
    this[key]?.let { readIntSet(it, "$what.$key") } ?: emptySet()

private fun readIntSet(value: JsonElement, what: String): Set<Int> {
    val array = value as? JsonArray ?: throw IllegalArgumentException("$what must be an array of integers")
    if (array.size > MAX_RULE_IDS) throw ApiFailureException(ApiErrors.LIMIT_EXCEEDED, "$what exceeds the rule ID limit")
    val result = linkedSetOf<Int>()
    array.forEachIndexed { index, element ->
        val id = (element as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.intOrNull
            ?: throw IllegalArgumentException("$what[$index] must be an integer")
        if (id < 1) throw IllegalArgumentException("$what[$index] must be greater than zero")
        if (!result.add(id)) throw IllegalArgumentException("$what[$index] is duplicated")
    }
    return result
}

private fun JsonObject.stringSetOrEmpty(key: String, what: String): Set<String> {
    val array = this[key] as? JsonArray ?: return if (key !in this) emptySet() else {
        throw IllegalArgumentException("$what.$key must be an array of strings")
    }
    if (array.size > MAX_RULESET_IDS) throw ApiFailureException(ApiErrors.LIMIT_EXCEEDED, "$what.$key exceeds the ruleset ID limit")
    val result = linkedSetOf<String>()
    array.forEachIndexed { index, element ->
        val id = element.stringOrNull()?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
            ?: throw IllegalArgumentException("$what.$key[$index] must be a non-empty ruleset ID")
        if (!result.add(id)) throw IllegalArgumentException("$what.$key[$index] is duplicated")
    }
    return result
}

private fun JsonObject.requireOnly(what: String, supported: Set<String>) {
    val unsupported = keys - supported
    if (unsupported.isNotEmpty()) {
        throw IllegalArgumentException("$what contains unsupported properties: ${unsupported.sorted().joinToString(",")}")
    }
}

private fun JsonPrimitive.numberIntOrNull(): Int? = takeIf { !isString }?.intOrNull

private fun intArray(values: Iterable<Int>): JsonArray = JsonArray(values.map(::JsonPrimitive))

private fun <T> unwrapDnr(result: DnrServiceResult<T>): T = when (result) {
    is DnrServiceResult.Success -> result.value
    is DnrServiceResult.Failure -> {
        val code = when (result.error) {
            DnrServiceError.UNAUTHORIZED,
            DnrServiceError.STALE_INSTALLATION,
            DnrServiceError.PERMISSION_DENIED,
            -> ApiErrors.PERMISSION_DENIED
            DnrServiceError.NOT_ACTIVATED -> ApiErrors.API_UNAVAILABLE
            DnrServiceError.LIMIT_EXCEEDED -> ApiErrors.LIMIT_EXCEEDED
            DnrServiceError.INVALID_ARGUMENT,
            DnrServiceError.UNKNOWN_RULESET,
            DnrServiceError.STORE_REJECTED,
            -> ApiErrors.INVALID_ARGUMENTS
            DnrServiceError.STORAGE_ERROR,
            DnrServiceError.CORRUPT_STATE,
            -> ApiErrors.STORAGE_ERROR
        }
        val detail = result.issues.takeIf { it.isNotEmpty() }
            ?.joinToString("; ") { "${it.path}: ${it.message}" }
            ?: result.message
        throw ApiFailureException(code, detail.take(MAX_ERROR_CHARS))
    }
}

private const val MAX_RULE_IDS = 5_000
private const val MAX_RULESET_IDS = 128
private const val MAX_ERROR_CHARS = 2_048
