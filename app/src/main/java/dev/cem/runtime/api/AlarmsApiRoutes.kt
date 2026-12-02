package dev.cem.runtime.api

import dev.cem.runtime.alarms.AlarmCreateInfo
import dev.cem.runtime.alarms.AlarmsLimitExceededException
import dev.cem.runtime.alarms.AlarmsPersistenceUnavailableException
import dev.cem.runtime.alarms.AlarmsService
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `alarms` methods with an injectable host clock and optional durable store. The `onAlarm` event is
 * timer-driven: the runtime owner polls [AlarmsService.poll] and delivers each due alarm; it is
 * never emitted directly by these calls.
 */
internal fun alarmsApiRoutes(alarms: AlarmsService): List<ApiRoute<ExtensionApiCaller>> = listOf(
    apiRoute("alarms.create", "alarms", 1..2) { caller, args ->
        val (name, info) = parseCreate(args)
        alarmsResult { alarms.create(caller.storagePartition, name, info) }
        ApiResult.Value(JsonNull)
    },
    apiRoute("alarms.get", "alarms", 0..1) { caller, args ->
        val alarm = alarms.get(caller.storagePartition, alarmName(args))
        ApiResult.Value(alarm?.toJson() ?: JsonNull)
    },
    apiRoute("alarms.getAll", "alarms", 0..0) { caller, _ ->
        ApiResult.Value(JsonArray(alarms.getAll(caller.storagePartition).map { it.toJson() }))
    },
    apiRoute("alarms.clear", "alarms", 0..1) { caller, args ->
        ApiResult.Value(JsonPrimitive(alarms.clear(caller.storagePartition, alarmName(args))))
    },
    apiRoute("alarms.clearAll", "alarms", 0..0) { caller, _ ->
        ApiResult.Value(JsonPrimitive(alarms.clearAll(caller.storagePartition)))
    },
)

private fun parseCreate(args: JsonArray): Pair<String, AlarmCreateInfo> {
    val name: String
    val infoObject: JsonObject
    if (args.size == 1) {
        name = ""
        infoObject = args.objectAt(0, "alarmInfo")
    } else {
        val rawName = args[0]
        name = when (rawName) {
            is JsonNull -> ""
            else -> rawName.stringOrNull()
                ?: throw IllegalArgumentException("name must be a string")
        }
        infoObject = args.objectAt(1, "alarmInfo")
    }

    val whenMillis = optionalFiniteDouble(infoObject, "when")?.let { value ->
        require(value >= 0.0 && value <= AlarmsService.MAX_SCHEDULED_MILLIS.toDouble()) {
            "when is outside the supported range"
        }
        value.toLong()
    }
    val delay = optionalFiniteDouble(infoObject, "delayInMinutes")
    val period = optionalFiniteDouble(infoObject, "periodInMinutes")
    val persist = when (val value = infoObject["persistAcrossSessions"]) {
        null, is JsonNull -> true
        else -> infoObject.booleanOrNull("persistAcrossSessions")
            ?: throw IllegalArgumentException("persistAcrossSessions must be a boolean")
    }
    return name to AlarmCreateInfo(whenMillis, delay, period, persist)
}

private fun optionalFiniteDouble(values: JsonObject, key: String): Double? {
    if (!values.containsKey(key)) return null
    if (values[key] is JsonNull) return null
    return values.doubleOrNull(key)
        ?: throw IllegalArgumentException("$key must be a finite number")
}

private fun alarmName(args: JsonArray): String {
    val value = args.firstOrNull() ?: return ""
    if (value is JsonNull) return ""
    return value.stringOrNull() ?: throw IllegalArgumentException("name must be a string")
}

private fun alarmsResult(block: () -> Unit) {
    try {
        block()
    } catch (exception: AlarmsPersistenceUnavailableException) {
        throw ApiFailureException(ApiErrors.API_UNAVAILABLE, exception.message)
    } catch (exception: AlarmsLimitExceededException) {
        throw ApiFailureException(ApiErrors.LIMIT_EXCEEDED, exception.message)
    }
}
