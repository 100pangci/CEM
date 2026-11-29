package dev.cem.runtime.storage

import java.nio.file.Path
import java.util.UUID
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalStorageQuotaTest {
    @Rule
    @JvmField
    val temporary = TemporaryFolder()

    private val profile = UUID.fromString("55555555-5555-4555-8555-555555555555")
    private lateinit var root: Path
    private lateinit var partition: StoragePartition
    private lateinit var storage: LocalStorage

    @Before
    fun setUp() {
        root = temporary.newFolder("root").toPath()
        partition = StoragePartition(profile, "extension-a")
        storage = LocalStorage(root, quotaBytes = 5)
    }

    @Test
    fun exceedingQuotaRollsBackTheWholeSet() {
        storage.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)))
        assertEquals(4, storage.getBytesInUse(partition))

        val exception = assertThrows(StorageQuotaExceededException::class.java) {
            storage.set(partition, testObject("c" to JsonPrimitive(1)))
        }

        assertEquals(6L, exception.requiredBytes)
        assertEquals(5, exception.quotaBytes)
        assertEquals(
            testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)),
            storage.get(partition),
        )
        assertEquals(4, storage.getBytesInUse(partition))
        assertFalse(
            listNames(storageDirectory(root, partition)).any { it.endsWith(".tmp") },
        )
    }

    @Test
    fun replacementThatExceedsQuotaLeavesTheOriginalValue() {
        storage.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)))
        assertEquals(4, storage.getBytesInUse(partition))

        assertThrows(StorageQuotaExceededException::class.java) {
            // "b" (1 raw key byte) + "long" (6 JSON bytes) = 7, so the total would be 9.
            storage.set(partition, testObject("b" to JsonPrimitive("long")))
        }

        assertEquals(
            testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)),
            storage.get(partition),
        )
        assertEquals(4, storage.getBytesInUse(partition))
    }

    @Test
    fun quotaBoundaryIsInclusive() {
        val boundary = LocalStorage(root, quotaBytes = 4)

        boundary.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)))

        assertEquals(4, boundary.getBytesInUse(partition))
        assertEquals(
            testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)),
            boundary.get(partition),
        )
    }

    @Test
    fun quotaIsPerPartitionNotGlobal() {
        val sameExtensionOtherProfile = StoragePartition(
            UUID.fromString("66666666-6666-4666-8666-666666666666"),
            "extension-a",
        )
        val otherExtensionSameProfile = StoragePartition(profile, "extension-b")

        storage.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)))
        storage.set(
            sameExtensionOtherProfile,
            testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)),
        )
        storage.set(
            otherExtensionSameProfile,
            testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)),
        )

        assertEquals(4, storage.getBytesInUse(partition))
        assertEquals(4, storage.getBytesInUse(sameExtensionOtherProfile))
        assertEquals(4, storage.getBytesInUse(otherExtensionSameProfile))
    }

    @Test
    fun removeAndClearReduceUsage() {
        storage.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)))
        assertEquals(4, storage.getBytesInUse(partition))

        storage.remove(partition, JsonPrimitive("a"))
        assertEquals(2, storage.getBytesInUse(partition))

        storage.clear(partition)
        assertEquals(0, storage.getBytesInUse(partition))
    }

    @Test
    fun unchangedSetAtTheQuotaBoundaryDoesNotFail() {
        storage.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(1)))
        assertEquals(4, storage.getBytesInUse(partition))

        assertEquals(
            emptyObject(),
            storage.set(partition, testObject("a" to JsonPrimitive(1))),
        )
        assertEquals(4, storage.getBytesInUse(partition))
    }
}
