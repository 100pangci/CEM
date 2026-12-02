package dev.cem.runtime.storage

import java.util.UUID
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionStorageTest {
    private val profile = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val otherProfile = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val partition = StoragePartition(profile, "extension-a")
    private val sameExtensionOtherProfile = StoragePartition(otherProfile, "extension-a")
    private val otherExtension = StoragePartition(profile, "extension-b")

    @Test
    fun storesValuesWithChromeSelectionSemantics() {
        val storage = SessionStorage()
        assertEquals(emptyObject(), storage.get(partition))

        val inserted = storage.set(
            partition,
            testObject("a" to JsonPrimitive(1), "nullValue" to JsonNull),
        )
        assertEquals(
            testObject(
                "a" to testObject("newValue" to JsonPrimitive(1)),
                "nullValue" to testObject("newValue" to JsonNull),
            ),
            inserted,
        )
        assertEquals(listOf("a", "nullValue"), storage.getKeys(partition))
        assertEquals(
            testObject("a" to JsonPrimitive(1), "nullValue" to JsonNull),
            storage.get(partition),
        )
        assertEquals(
            testObject("missing" to JsonPrimitive(7)),
            storage.get(partition, testObject("missing" to JsonPrimitive(7))),
        )
        assertEquals(
            emptyObject(),
            storage.get(partition, testArray(JsonPrimitive("missing"))),
        )
        assertEquals(emptyObject(), storage.set(partition, emptyObject()))
        assertEquals(
            emptyObject(),
            storage.set(partition, testObject("a" to JsonPrimitive(1))),
        )
    }

    @Test
    fun getBytesInUseMatchesTheLocalMeasurementModel() {
        val storage = SessionStorage()
        storage.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(true)))

        // Key "a" (1 byte) + "1" (1 byte); key "b" (1 byte) + "true" (4 bytes).
        assertEquals(2, storage.getBytesInUse(partition, JsonPrimitive("a")))
        assertEquals(7, storage.getBytesInUse(partition))
        assertEquals(7, storage.getBytesInUse(partition, testArray(JsonPrimitive("a"), JsonPrimitive("b"))))
        assertEquals(0, storage.getBytesInUse(partition, testArray()))
        assertEquals(0, storage.getBytesInUse(partition, JsonPrimitive("missing")))
        assertThrows(IllegalArgumentException::class.java) {
            storage.getBytesInUse(partition, testObject("a" to JsonPrimitive(1)))
        }
    }

    @Test
    fun removeAndClearReturnOldValues() {
        val storage = SessionStorage()
        storage.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(2)))

        assertEquals(
            testObject("a" to testObject("oldValue" to JsonPrimitive(1))),
            storage.remove(partition, testArray(JsonPrimitive("a"), JsonPrimitive("missing"))),
        )
        assertEquals(
            testObject(
                "b" to testObject("oldValue" to JsonPrimitive(2)),
            ),
            storage.clear(partition),
        )
        assertEquals(emptyObject(), storage.get(partition))
        assertEquals(emptyObject(), storage.clear(partition))
        assertThrows(IllegalArgumentException::class.java) {
            storage.remove(partition, JsonNull)
        }
    }

    @Test
    fun quotaRejectsTheWholeMutationAndLeavesThePreviousValue() {
        val storage = SessionStorage(quotaBytes = 8)
        storage.set(partition, testObject("a" to JsonPrimitive(1)))

        assertThrows(StorageQuotaExceededException::class.java) {
            storage.set(partition, testObject("big" to JsonPrimitive("x".repeat(100))))
        }
        assertEquals(testObject("a" to JsonPrimitive(1)), storage.get(partition))
        assertEquals(listOf("a"), storage.getKeys(partition))
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun rejectsNonJsonValuesWithoutStoringThem() {
        val storage = SessionStorage()
        assertThrows(IllegalArgumentException::class.java) {
            storage.set(partition, testObject("bad" to JsonUnquotedLiteral("NaN")))
        }
        assertEquals(emptyObject(), storage.get(partition))
    }

    @Test
    fun partitionsAreIsolatedAndPurgeIsExtensionScoped() {
        val storage = SessionStorage()
        storage.set(partition, testObject("value" to JsonPrimitive(1)))
        storage.set(sameExtensionOtherProfile, testObject("value" to JsonPrimitive(2)))
        storage.set(otherExtension, testObject("value" to JsonPrimitive(3)))

        assertEquals(testObject("value" to JsonPrimitive(1)), storage.get(partition))
        assertEquals(
            testObject("value" to JsonPrimitive(2)),
            storage.get(sameExtensionOtherProfile),
        )
        assertEquals(testObject("value" to JsonPrimitive(3)), storage.get(otherExtension))

        storage.purgeExtension("extension-a")
        assertEquals(emptyObject(), storage.get(partition))
        assertEquals(emptyObject(), storage.get(sameExtensionOtherProfile))
        assertEquals(testObject("value" to JsonPrimitive(3)), storage.get(otherExtension))

        storage.clearAll()
        assertEquals(emptyObject(), storage.get(otherExtension))
        assertTrue(storage.getKeys(otherExtension).isEmpty())
    }
}
