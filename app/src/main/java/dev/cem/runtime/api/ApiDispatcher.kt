package dev.cem.runtime.api

import dev.cem.contract.JsonScanResult
import dev.cem.contract.StrictJsonPreScan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The owner supplies A only after authorizing a live context. JSON cannot select A. */
internal class ApiDispatcher<A>(
    routes: List<ApiRoute<A>>,
    private val contextAllows: (A, String) -> Boolean = { _, _ -> true },
    private val hasGrant: (A, String) -> Boolean,
) {
    private val routes = routes.associateBy(ApiRoute<A>::method).also { require(it.size == routes.size) }

    fun registeredMethods(): Set<String> = routes.keys.toSet()

    /**
     * Methods that are both registered and currently permitted for [authority].
     *
     * The result is the only source a host may use to expose methods to extension
     * JavaScript. A schema declaration alone is never enough.
     */
    fun registeredMethods(authority: A): Set<String> = routes.values.asSequence()
        .filter { (it.permission == null || hasGrant(authority, it.permission)) && contextAllows(authority, it.method) }
        .mapTo(linkedSetOf()) { it.method }

    fun <R> dispatch(authority: A, wire: String, reject: (String) -> R, apply: (A, ApiOperation<A>, JsonArray) -> R): R {
        if (wire.length > MAX_CHARS) return reject("LIMIT_EXCEEDED")
        if (StrictJsonPreScan.scan(wire, MAX_DEPTH) != JsonScanResult.Ok) return reject("MALFORMED_REQUEST")
        val request = try { Json.parseToJsonElement(wire) as? JsonObject } catch (_: IllegalArgumentException) { null }
            ?: return reject("MALFORMED_REQUEST")
        if (request.keys != REQUEST_KEYS) return reject("MALFORMED_REQUEST")
        val method = (request["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return reject("MALFORMED_REQUEST")
        val args = request["args"] as? JsonArray ?: return reject("MALFORMED_REQUEST")
        val route = routes[method] ?: return reject("API_UNAVAILABLE")
        if (route.permission != null && !hasGrant(authority, route.permission)) return reject("PERMISSION_DENIED")
        if (!contextAllows(authority, route.method)) return reject("PERMISSION_DENIED")
        if (args.size !in route.arguments) return reject("INVALID_ARGUMENTS")
        return apply(authority, route.operation, args)
    }

    private companion object {
        const val MAX_CHARS = 65_536
        const val MAX_DEPTH = 32
        val REQUEST_KEYS = setOf("method", "args")
    }
}

internal data class ApiRoute<A>(
    val method: String,
    val permission: String?,
    val arguments: IntRange,
    val operation: ApiOperation<A>,
)

internal fun interface ApiOperation<A> {
    fun invoke(authority: A, args: JsonArray): ApiResult
}

internal sealed interface ApiResult {
    data class Value(val value: kotlinx.serialization.json.JsonElement) : ApiResult

    /**
     * A committed storage mutation. [areaName] is Chrome's `onChanged` area name ("local" or
     * "session"); the owner must label the event and, for session, apply its access-level policy
     * to each destination.
     */
    data class StorageChanged(
        val changes: JsonObject,
        val areaName: String = "local",
    ) : ApiResult
}
