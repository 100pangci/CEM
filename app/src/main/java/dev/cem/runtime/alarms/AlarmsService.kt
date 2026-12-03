package dev.cem.runtime.alarms

import dev.cem.runtime.storage.StoragePartition
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class Alarm(
    val name: String,
    val scheduledTime: Long,
    val periodInMinutes: Double?,
    val persistAcrossSessions: Boolean,
) {
    init {
        require(name.length <= AlarmsService.MAX_NAME_CHARS) { "alarm name is too long" }
        require(scheduledTime in 0..AlarmsService.MAX_SCHEDULED_MILLIS) {
            "scheduledTime is outside the supported range"
        }
        periodInMinutes?.let {
            require(it.isFinite() && it >= AlarmsService.MIN_PERIOD_MINUTES) {
                "periodInMinutes is below the minimum"
            }
            require(it <= AlarmsService.MAX_PERIOD_MINUTES) { "periodInMinutes is too large" }
        }
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("scheduledTime", scheduledTime)
        periodInMinutes?.let { put("periodInMinutes", it) }
        put("persistAcrossSessions", persistAcrossSessions)
    }
}

internal data class AlarmCreateInfo(
    val whenMillis: Long? = null,
    val delayInMinutes: Double? = null,
    val periodInMinutes: Double? = null,
    val persistAcrossSessions: Boolean = true,
)

internal data class DueAlarm(val partition: StoragePartition, val alarm: Alarm)

/** Requested persistence cannot be backed by a durable store in this host. */
internal class AlarmsPersistenceUnavailableException :
    IllegalStateException("alarms that persist across sessions require a durable alarm store")

/** The per-extension alarm table is full. */
internal class AlarmsLimitExceededException :
    IllegalStateException("too many alarms for this extension")

/**
 * Host-independent `chrome.alarms` scheduling.
 *
 * The service is in-memory and thread-safe. A host that can persist alarms injects a [persist]
 * callback and restores previously stored alarms with [restore]; without that callback, requests
 * for `persistAcrossSessions = true` fail instead of silently losing alarms on restart. `poll` is
 * the only source of `alarms.onAlarm`; the runtime owner must call it from a bounded scheduler and
 * deliver each [DueAlarm] to the matching extension/profile contexts.
 */
internal class AlarmsService(
    private val clock: () -> Long = System::currentTimeMillis,
    private val persist: ((StoragePartition, List<Alarm>) -> Unit)? = null,
) {
    private val partitions = LinkedHashMap<StoragePartition, LinkedHashMap<String, Alarm>>()

    val supportsPersistence: Boolean get() = persist != null

    fun nowMillis(): Long = clock()

    @Synchronized
    fun create(
        partition: StoragePartition,
        name: String = "",
        info: AlarmCreateInfo = AlarmCreateInfo(),
    ): Alarm {
        require(name.length <= MAX_NAME_CHARS) { "alarm name is too long" }

        info.whenMillis?.let {
            require(it in 0..MAX_SCHEDULED_MILLIS) { "when is outside the supported range" }
        }
        info.delayInMinutes?.let {
            require(it.isFinite() && it >= 0.0) { "delayInMinutes must be a finite non-negative number" }
        }
        info.periodInMinutes?.let {
            require(it.isFinite() && it > 0.0) { "periodInMinutes must be a finite positive number" }
        }
        if (info.persistAcrossSessions && persist == null) {
            throw AlarmsPersistenceUnavailableException()
        }

        val now = clock()
        val period = info.periodInMinutes?.coerceIn(MIN_PERIOD_MINUTES, MAX_PERIOD_MINUTES)
        val delayMinutes = when {
            info.whenMillis != null -> null
            info.delayInMinutes != null -> info.delayInMinutes.coerceIn(MIN_PERIOD_MINUTES, MAX_PERIOD_MINUTES)
            // Chrome's create() with only periodInMinutes fires the first time after that period.
            period != null -> period
            else -> 1.0
        }
        val scheduledTime = info.whenMillis ?: safeAdd(now, minutesToMillis(delayMinutes!!))

        val alarms = partitions.getOrPut(partition) { LinkedHashMap() }
        if (name !in alarms && alarms.size >= MAX_ALARMS_PER_PARTITION) {
            throw AlarmsLimitExceededException()
        }
        val alarm = Alarm(name, scheduledTime, period, info.persistAcrossSessions)
        alarms[name] = alarm
        save(partition)
        return alarm
    }

    @Synchronized
    fun get(partition: StoragePartition, name: String = ""): Alarm? =
        partitions[partition]?.get(name)

    @Synchronized
    fun getAll(partition: StoragePartition): List<Alarm> =
        partitions[partition]?.values?.toList().orEmpty()

    @Synchronized
    fun clear(partition: StoragePartition, name: String = ""): Boolean {
        val alarms = partitions[partition] ?: return false
        val removed = alarms.remove(name) != null
        if (removed) {
            if (alarms.isEmpty()) partitions.remove(partition)
            save(partition)
        }
        return removed
    }

    @Synchronized
    fun clearAll(partition: StoragePartition): Boolean {
        val removed = partitions.remove(partition) != null
        if (removed) save(partition)
        return removed
    }

    /**
     * Returns every alarm due at [nowMillis] and reschedules periodic alarms past the current
     * time. A missed period produces exactly one event, matching Chrome's wake-from-sleep
     * behavior.
     */
    @Synchronized
    fun poll(nowMillis: Long = clock()): List<DueAlarm> {
        require(nowMillis >= 0) { "nowMillis must be non-negative" }
        val due = mutableListOf<DueAlarm>()
        val schedule = partitions.entries.iterator()
        while (schedule.hasNext()) {
            val (partition, alarms) = schedule.next()
            var changed = false
            val iterator = alarms.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val alarm = entry.value
                if (alarm.scheduledTime > nowMillis) continue

                due += DueAlarm(partition, alarm)
                changed = true
                val period = alarm.periodInMinutes
                if (period == null) {
                    iterator.remove()
                    continue
                }
                val periodMillis = minutesToMillis(period)
                val elapsed = nowMillis - alarm.scheduledTime
                val skippedPeriods = elapsed / periodMillis + 1
                val remaining = MAX_SCHEDULED_MILLIS - alarm.scheduledTime
                val next = if (skippedPeriods > remaining / periodMillis) {
                    MAX_SCHEDULED_MILLIS
                } else {
                    alarm.scheduledTime + skippedPeriods * periodMillis
                }
                entry.setValue(alarm.copy(scheduledTime = next))
            }
            if (alarms.isEmpty()) schedule.remove()
            if (changed) save(partition)
        }
        return due
    }

    @Synchronized
    fun nextScheduledTimeMillis(): Long? =
        partitions.values.asSequence()
            .flatMap { it.values.asSequence() }
            .minOfOrNull { it.scheduledTime }

    /**
     * Rehydrates alarms previously persisted by the host. Persistent and non-persistent alarms are
     * both accepted: the store decides what it kept, and filtering by namespace here would lose
     * evidence of an inconsistent store.
     */
    @Synchronized
    fun restore(partition: StoragePartition, alarms: List<Alarm>) {
        require(alarms.size <= MAX_ALARMS_PER_PARTITION) { "too many alarms for this extension" }
        val restored = LinkedHashMap<String, Alarm>()
        for (alarm in alarms) restored[alarm.name] = alarm
        if (restored.isEmpty()) partitions.remove(partition) else partitions[partition] = restored
    }

    @Synchronized
    fun snapshot(partition: StoragePartition): List<Alarm> = getAll(partition)

    @Synchronized
    fun purgeExtension(extensionId: String) {
        partitions.keys.removeAll { it.extensionId == extensionId }
    }

    @Synchronized
    fun clearAllData() {
        partitions.clear()
    }

    private fun save(partition: StoragePartition) {
        val callback = persist ?: return
        val persistent = partitions[partition]?.values
            ?.filter { it.persistAcrossSessions }
            .orEmpty()
        callback(partition, persistent)
    }

    private fun minutesToMillis(minutes: Double): Long =
        (minutes * 60_000.0).toLong().coerceIn(1L, MAX_SCHEDULED_MILLIS)

    private fun safeAdd(left: Long, right: Long): Long =
        if (right > MAX_SCHEDULED_MILLIS - left) MAX_SCHEDULED_MILLIS else left + right

    companion object {
        const val MAX_ALARMS_PER_PARTITION: Int = 1_024
        const val MAX_NAME_CHARS: Int = 4_096
        const val MIN_PERIOD_MINUTES: Double = 0.5
        const val MAX_PERIOD_MINUTES: Double = 10.0 * 365.0 * 24.0 * 60.0
        const val MAX_SCHEDULED_MILLIS: Long = Long.MAX_VALUE / 2
    }
}
