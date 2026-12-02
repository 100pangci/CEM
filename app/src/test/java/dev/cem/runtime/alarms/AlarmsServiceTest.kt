package dev.cem.runtime.alarms

import dev.cem.runtime.storage.StoragePartition
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmsServiceTest {
    private val profile = UUID.fromString("55555555-5555-4555-8555-555555555555")
    private val partition = StoragePartition(profile, "extension-a")
    private val other = StoragePartition(profile, "extension-b")
    private var now = 0L

    private fun service(
        persist: ((StoragePartition, List<Alarm>) -> Unit)? = null,
    ): AlarmsService = AlarmsService(clock = { now }, persist = persist)

    @Test
    fun createUsesDelayPeriodAndChromeDefaults() {
        val service = service()
        val alarm = service.create(
            partition,
            "one",
            AlarmCreateInfo(delayInMinutes = 1.0, persistAcrossSessions = false),
        )
        assertEquals(60_000, alarm.scheduledTime)
        assertNull(alarm.periodInMinutes)
        assertEquals("one", service.get(partition, "one")?.name)
        assertEquals(listOf(alarm), service.getAll(partition))

        val defaultName = service.create(
            partition,
            info = AlarmCreateInfo(whenMillis = 5_000, persistAcrossSessions = false),
        )
        assertEquals("", defaultName.name)
        assertEquals(5_000, defaultName.scheduledTime)

        now = 1_000
        val periodOnly = service.create(
            partition,
            "periodic",
            AlarmCreateInfo(periodInMinutes = 0.1, persistAcrossSessions = false),
        )
        assertEquals(AlarmsService.MIN_PERIOD_MINUTES, periodOnly.periodInMinutes)
        assertEquals(1_000 + 30_000, periodOnly.scheduledTime)
    }

    @Test
    fun pollFiresOnceAndReschedulesPeriodicAlarms() {
        val service = service()
        service.create(
            partition,
            "periodic",
            AlarmCreateInfo(periodInMinutes = 1.0, persistAcrossSessions = false),
        )

        val first = service.poll(60_000)
        assertEquals(1, first.size)
        assertEquals(60_000, first.single().alarm.scheduledTime)
        assertEquals(partition, first.single().partition)
        assertEquals(120_000, service.get(partition, "periodic")!!.scheduledTime)

        assertTrue(service.poll(60_000).isEmpty())
        assertEquals(1, service.poll(120_000).size)
    }

    @Test
    fun missedPeriodsProduceOneEventAndTheNextFutureSchedule() {
        val service = service()
        service.create(
            partition,
            "periodic",
            AlarmCreateInfo(periodInMinutes = 1.0, persistAcrossSessions = false),
        )

        val due = service.poll(600_000)
        assertEquals(1, due.size)
        assertEquals(60_000, due.single().alarm.scheduledTime)
        assertEquals(660_000, service.get(partition, "periodic")!!.scheduledTime)
        assertTrue(service.poll(600_000).isEmpty())
    }

    @Test
    fun oneShotAlarmsAreRemovedWhenTheyFire() {
        val service = service()
        service.create(partition, "once", AlarmCreateInfo(whenMillis = 1_000, persistAcrossSessions = false))
        assertEquals(1, service.poll(1_000).size)
        assertNull(service.get(partition, "once"))
        assertNull(service.nextScheduledTimeMillis())
    }

    @Test
    fun persistenceMustBeBackedByDurableStorage() {
        val service = service()
        assertThrows(AlarmsPersistenceUnavailableException::class.java) {
            service.create(partition, "persistent", AlarmCreateInfo(delayInMinutes = 1.0))
        }

        val saves = mutableListOf<List<Alarm>>()
        val persistent = service { _, alarms -> saves += alarms }
        persistent.create(partition, "persistent", AlarmCreateInfo(delayInMinutes = 1.0))
        persistent.create(
            partition,
            "session-only",
            AlarmCreateInfo(delayInMinutes = 1.0, persistAcrossSessions = false),
        )
        assertEquals(listOf("persistent"), saves.last().map { it.name })
        assertEquals(setOf("persistent", "session-only"), persistent.getAll(partition).map { it.name }.toSet())
    }

    @Test
    fun restoreRehydratesPreviouslyPersistedAlarms() {
        val service = service()
        val restored = Alarm("restored", 1_000, 1.0, persistAcrossSessions = true)
        service.restore(partition, listOf(restored))

        assertEquals(restored, service.get(partition, "restored"))
        val due = service.poll(1_000)
        assertEquals(listOf(restored), due.map { it.alarm })
        assertEquals(61_000, service.get(partition, "restored")!!.scheduledTime)
    }

    @Test
    fun clearAndClearAllReportWhetherAnythingWasRemoved() {
        val service = service()
        service.create(partition, "a", AlarmCreateInfo(whenMillis = 1_000, persistAcrossSessions = false))
        service.create(partition, "b", AlarmCreateInfo(whenMillis = 2_000, persistAcrossSessions = false))

        assertTrue(service.clear(partition, "a"))
        assertEquals(false, service.clear(partition, "a"))
        assertEquals(listOf("b"), service.getAll(partition).map { it.name })
        assertTrue(service.clearAll(partition))
        assertEquals(false, service.clearAll(partition))
    }

    @Test
    fun partitionsAreIsolatedAndPurgeIsExtensionScoped() {
        val service = service()
        service.create(partition, "same", AlarmCreateInfo(whenMillis = 1_000, persistAcrossSessions = false))
        service.create(other, "same", AlarmCreateInfo(whenMillis = 2_000, persistAcrossSessions = false))

        assertEquals(1_000, service.get(partition, "same")!!.scheduledTime)
        assertEquals(2_000, service.get(other, "same")!!.scheduledTime)

        service.purgeExtension("extension-a")
        assertNull(service.get(partition, "same"))
        assertEquals(2_000, service.get(other, "same")!!.scheduledTime)
    }

    @Test
    fun perPartitionAlarmTableIsBounded() {
        val service = service()
        repeat(AlarmsService.MAX_ALARMS_PER_PARTITION) { index ->
            service.create(
                partition,
                "alarm-$index",
                AlarmCreateInfo(whenMillis = 1_000, persistAcrossSessions = false),
            )
        }
        assertThrows(AlarmsLimitExceededException::class.java) {
            service.create(
                partition,
                "overflow",
                AlarmCreateInfo(whenMillis = 1_000, persistAcrossSessions = false),
            )
        }
    }
}
