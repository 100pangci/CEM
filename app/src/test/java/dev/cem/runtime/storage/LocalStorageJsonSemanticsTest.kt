package dev.cem.runtime.storage

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalStorageJsonSemanticsTest {
    @Rule
    @JvmField
    val temporary = TemporaryFolder()

    private val profile = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val otherProfile = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private lateinit var root: Path
    private lateinit var storage: LocalStorage
    private lateinit var partition: StoragePartition

    @Before
    fun setUp() {
        root = temporary.newFolder("root").toPath()
        storage = LocalStorage(root)
        partition = StoragePartition(profile, "extension-a")
    }

    @Test
    fun getSupportsAllStringArrayAndDefaultSelection() {
        storage.set(
            partition,
            testObject(
                "a" to JsonPrimitive(1),
                "b" to testObject(
                    "nested" to testArray(JsonPrimitive(true), JsonNull),
                ),
                "nullValue" to JsonNull,
            ),
        )

        val all = storage.get(partition)
        assertEquals(3, all.size)
        assertEquals(JsonPrimitive(1), all["a"])
        assertEquals(testObject("nested" to testArray(JsonPrimitive(true), JsonNull)), all["b"])
        assertTrue(all.containsKey("nullValue"))
        assertEquals(JsonNull, all["nullValue"])

        assertEquals(
            testObject("a" to JsonPrimitive(1)),
            storage.get(partition, JsonPrimitive("a")),
        )
        assertEquals(
            testObject("a" to JsonPrimitive(1), "nullValue" to JsonNull),
            storage.get(
                partition,
                testArray(JsonPrimitive("a"), JsonPrimitive("missing"), JsonPrimitive("nullValue")),
            ),
        )
        assertEquals(
            testObject(
                "a" to JsonPrimitive(1),
                "missing" to JsonPrimitive(7),
                "nullValue" to JsonNull,
            ),
            storage.get(
                partition,
                testObject(
                    "a" to JsonPrimitive(99),
                    "missing" to JsonPrimitive(7),
                    "nullValue" to JsonPrimitive(99),
                ),
            ),
        )
        assertEquals(emptyObject(), storage.get(partition, testArray()))
        assertEquals(emptyObject(), storage.get(partition, JsonPrimitive("missing")))
    }

    @Test
    fun getOnAnEmptyPartitionDoesNotCreateFiles() {
        assertEquals(emptyObject(), storage.get(partition))
        assertTrue(Files.notExists(root.resolve(profile.toString())))
    }

    @Test
    fun setReturnsOldAndNewValuesLikeChromeOnChanged() {
        val inserted = storage.set(
            partition,
            testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive("x")),
        )
        assertEquals(
            testObject(
                "a" to testObject("newValue" to JsonPrimitive(1)),
                "b" to testObject("newValue" to JsonPrimitive("x")),
            ),
            inserted,
        )

        val replaced = storage.set(partition, testObject("a" to JsonPrimitive(2)))
        assertEquals(
            testObject(
                "a" to testObject(
                    "oldValue" to JsonPrimitive(1),
                    "newValue" to JsonPrimitive(2),
                ),
            ),
            replaced,
        )

        assertEquals(emptyObject(), storage.set(partition, testObject("a" to JsonPrimitive(2))))
        assertEquals(emptyObject(), storage.set(partition, emptyObject()))
        assertEquals(
            testObject("a" to JsonPrimitive(2), "b" to JsonPrimitive("x")),
            storage.get(partition),
        )
    }

    @Test
    fun nullIsAStoredValueAndReportsBothChangeSides() {
        val inserted = storage.set(partition, testObject("a" to JsonNull))
        assertEquals(
            testObject("a" to testObject("newValue" to JsonNull)),
            inserted,
        )

        val replaced = storage.set(partition, testObject("a" to JsonPrimitive(1)))
        assertEquals(
            testObject(
                "a" to testObject("oldValue" to JsonNull, "newValue" to JsonPrimitive(1)),
            ),
            replaced,
        )
    }

    @Test
    fun removeReturnsOnlyExistingKeys() {
        storage.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(2)))

        assertEquals(
            testObject("a" to testObject("oldValue" to JsonPrimitive(1))),
            storage.remove(
                partition,
                testArray(JsonPrimitive("a"), JsonPrimitive("missing")),
            ),
        )
        assertEquals(testObject("b" to JsonPrimitive(2)), storage.get(partition))
        assertEquals(emptyObject(), storage.remove(partition, testArray()))
        assertEquals(emptyObject(), storage.remove(partition, JsonPrimitive("missing")))
    }

    @Test
    fun clearReturnsEveryOldValueAndIsIdempotent() {
        storage.set(
            partition,
            testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive("two")),
        )

        assertEquals(
            testObject(
                "a" to testObject("oldValue" to JsonPrimitive(1)),
                "b" to testObject("oldValue" to JsonPrimitive("two")),
            ),
            storage.clear(partition),
        )
        assertEquals(emptyObject(), storage.get(partition))
        assertEquals(emptyObject(), storage.clear(partition))
    }

    @Test
    fun getBytesInUseCountsSelectedStoredItems() {
        storage.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(true)))

        // Raw key "a" = 1 byte, value 1 = 1 byte. Raw key "b" = 1 byte, value true = 4 bytes.
        assertEquals(2, storage.getBytesInUse(partition, JsonPrimitive("a")))
        assertEquals(7, storage.getBytesInUse(partition, testArray(JsonPrimitive("a"), JsonPrimitive("b"))))
        assertEquals(2, storage.getBytesInUse(partition, testArray(JsonPrimitive("a"), JsonPrimitive("missing"))))
        assertEquals(7, storage.getBytesInUse(partition))
        assertEquals(0, storage.getBytesInUse(partition, testArray()))
        assertEquals(0, storage.getBytesInUse(partition, JsonPrimitive("missing")))
    }

    @Test
    fun getBytesInUseMeasuresUtf8AndCanonicalObjects() {
        storage.set(
            partition,
            testObject(
                "é" to JsonPrimitive("x"),
                "object" to testObject("b" to JsonPrimitive(2), "a" to JsonPrimitive(1)),
            ),
        )

        // Raw key "é" is 2 UTF-8 bytes; value "x" is 3 bytes (including its JSON quotes).
        assertEquals(5, storage.getBytesInUse(partition, JsonPrimitive("é")))
        // The stored object is measured with sorted keys, independent of insertion order.
        val forward = testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(2))
        val reverse = testObject("b" to JsonPrimitive(2), "a" to JsonPrimitive(1))
        val first = LocalStorage(temporary.newFolder("first").toPath())
        val second = LocalStorage(temporary.newFolder("second").toPath())
        val firstPartition = StoragePartition(profile, "extension-a")
        val secondPartition = StoragePartition(profile, "extension-b")
        first.set(firstPartition, testObject("value" to forward))
        second.set(secondPartition, testObject("value" to reverse))
        assertEquals(
            first.getBytesInUse(firstPartition),
            second.getBytesInUse(secondPartition),
        )
    }

    @Test
    fun partitionsAreIsolatedByProfileAndExtension() {
        val sameExtensionOtherProfile = StoragePartition(otherProfile, "extension-a")
        val otherExtensionSameProfile = StoragePartition(profile, "extension-b")

        storage.set(partition, testObject("value" to JsonPrimitive(1)))
        storage.set(sameExtensionOtherProfile, testObject("value" to JsonPrimitive(2)))
        storage.set(otherExtensionSameProfile, testObject("value" to JsonPrimitive(3)))

        assertEquals(testObject("value" to JsonPrimitive(1)), storage.get(partition))
        assertEquals(
            testObject("value" to JsonPrimitive(2)),
            storage.get(sameExtensionOtherProfile),
        )
        assertEquals(
            testObject("value" to JsonPrimitive(3)),
            storage.get(otherExtensionSameProfile),
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun rejectsInvalidGetAndBytesInUseSelectors() {
        assertThrows(IllegalArgumentException::class.java) {
            storage.get(partition, JsonPrimitive(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.get(partition, testArray(JsonPrimitive(1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.get(partition, testObject("a" to JsonUnquotedLiteral("NaN")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.getBytesInUse(partition, testObject("a" to JsonPrimitive(1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.getBytesInUse(partition, testArray(JsonPrimitive("a"), JsonPrimitive(1)))
        }
    }

    @Test
    fun rejectsInvalidRemoveSelectors() {
        assertThrows(IllegalArgumentException::class.java) {
            storage.remove(partition, JsonNull)
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.remove(partition, testObject("a" to JsonPrimitive(1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.remove(partition, testArray(JsonPrimitive(1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.remove(partition, JsonPrimitive(1))
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun rejectsNonJsonValuesWithoutWriting() {
        assertThrows(IllegalArgumentException::class.java) {
            storage.set(partition, testObject("bad" to JsonUnquotedLiteral("NaN")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.set(partition, testObject("bad" to JsonUnquotedLiteral("Infinity")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.set(
                partition,
                testObject("nested" to testArray(JsonUnquotedLiteral("-Infinity"))),
            )
        }
        assertEquals(emptyObject(), storage.get(partition))
        assertTrue(Files.notExists(root.resolve(profile.toString())))
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun rejectsUnquotedJsonLiteralThatOffersARawDocument() {
        assertThrows(IllegalArgumentException::class.java) {
            storage.set(
                partition,
                testObject("bad" to JsonUnquotedLiteral("{\"injected\":1}")),
            )
        }
        assertEquals(emptyObject(), storage.get(partition))
    }

    @Test
    fun rejectsValuesDeeperThanTheJsonDepthLimit() {
        var nested: JsonElement = JsonPrimitive(1)
        repeat(70) {
            nested = testObject("nested" to nested)
        }

        assertThrows(IllegalArgumentException::class.java) {
            storage.set(partition, testObject("deep" to nested))
        }
        assertEquals(emptyObject(), storage.get(partition))
    }
}
