package dev.cem.runtime.storage

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalStoragePersistenceTest {
    @Rule
    @JvmField
    val temporary = TemporaryFolder()

    private val profile = UUID.fromString("33333333-3333-4333-8333-333333333333")
    private val otherProfile = UUID.fromString("44444444-4444-4444-8444-444444444444")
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
    fun valuesSurviveAProcessRestart() {
        val value = testObject(
            "string" to JsonPrimitive("你好"),
            "integer" to JsonPrimitive(1234567890123L),
            "float" to JsonPrimitive(1.5),
            "boolean" to JsonPrimitive(true),
            "nullValue" to JsonNull,
            "nested" to testObject(
                "array" to testArray(JsonPrimitive(1), JsonPrimitive("two"), JsonNull),
            ),
        )
        storage.set(partition, value)
        val bytes = storage.getBytesInUse(partition)

        val reopened = LocalStorage(root)

        assertEquals(value, reopened.get(partition))
        assertEquals(bytes, reopened.getBytesInUse(partition))
    }

    @Test
    fun clearSurvivesAProcessRestart() {
        storage.set(partition, testObject("a" to JsonPrimitive(1)))
        storage.clear(partition)

        val reopened = LocalStorage(root)

        assertEquals(emptyObject(), reopened.get(partition))
        assertEquals(0, reopened.getBytesInUse(partition))
    }

    @Test
    fun removeSurvivesAProcessRestart() {
        storage.set(partition, testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(2)))
        storage.remove(partition, JsonPrimitive("a"))

        val reopened = LocalStorage(root)

        assertEquals(testObject("b" to JsonPrimitive(2)), reopened.get(partition))
    }

    @Test
    fun corruptJsonIsRejectedInsteadOfSilentlyReset() {
        storage.set(partition, testObject("a" to JsonPrimitive(1)))
        val file = storageFilePath(root, partition)
        Files.write(file, "{not json".toByteArray(Charsets.UTF_8))

        assertThrows(StorageCorruptionException::class.java) {
            storage.get(partition)
        }
        assertThrows(StorageCorruptionException::class.java) {
            storage.set(partition, testObject("b" to JsonPrimitive(2)))
        }
    }

    @Test
    fun nonObjectAndInvalidUtf8DocumentsAreRejected() {
        storage.set(partition, testObject("a" to JsonPrimitive(1)))
        val file = storageFilePath(root, partition)

        Files.write(file, "[1,2]".toByteArray(Charsets.UTF_8))
        assertThrows(StorageCorruptionException::class.java) {
            storage.get(partition)
        }

        Files.write(file, byteArrayOf(0xC3.toByte(), 0x28))
        assertThrows(StorageCorruptionException::class.java) {
            storage.get(partition)
        }
    }

    @Test
    fun nonJsonLiteralsInTheFileAreRejected() {
        storage.set(partition, testObject("a" to JsonPrimitive(1)))
        val file = storageFilePath(root, partition)

        Files.write(file, "{\"a\":NaN}".toByteArray(Charsets.UTF_8))

        assertThrows(StorageCorruptionException::class.java) {
            storage.get(partition)
        }
    }

    @Test
    fun successfulWriteLeavesOnlyTheStorageFile() {
        storage.set(partition, testObject("a" to JsonPrimitive(1)))

        assertEquals(listOf("storage.json"), listNames(storageDirectory(root, partition)))
        assertTrue(
            Files.readAllBytes(storageFilePath(root, partition)).toString(Charsets.UTF_8)
                .startsWith("{"),
        )
    }

    @Test
    fun staleTemporaryFilesAreIgnored() {
        storage.set(partition, testObject("a" to JsonPrimitive(1)))
        Files.write(
            storageDirectory(root, partition).resolve(".storage-stale.tmp"),
            byteArrayOf('{'.code.toByte()),
        )

        assertEquals(testObject("a" to JsonPrimitive(1)), storage.get(partition))
        storage.set(partition, testObject("b" to JsonPrimitive(2)))
        assertEquals(
            testObject("a" to JsonPrimitive(1), "b" to JsonPrimitive(2)),
            storage.get(partition),
        )
    }

    @Test
    fun rootMayNotBeASymbolicLink() {
        val real = temporary.newFolder("real-root").toPath()
        val link = temporary.getRoot().toPath().resolve("linked-root")
        try {
            Files.createSymbolicLink(link, real)
        } catch (exception: Exception) {
            Assume.assumeNoException(exception)
            return
        }

        assertThrows(LocalStorageException::class.java) {
            LocalStorage(link)
        }
    }

    @Test
    fun partitionDirectoryMayNotBeASymbolicLink() {
        val profileDirectory = Files.createDirectory(root.resolve(profile.toString()))
        val outside = temporary.newFolder("outside").toPath()
        val link = profileDirectory.resolve(partition.directoryName)
        try {
            Files.createSymbolicLink(link, outside)
        } catch (exception: Exception) {
            Assume.assumeNoException(exception)
            return
        }

        assertThrows(LocalStorageException::class.java) {
            storage.get(partition)
        }
        assertThrows(LocalStorageException::class.java) {
            storage.set(partition, testObject("a" to JsonPrimitive(1)))
        }
    }

    @Test
    fun storageFileMayNotBeASymbolicLink() {
        storage.set(partition, testObject("a" to JsonPrimitive(1)))
        val file = storageFilePath(root, partition)
        val target = temporary.newFile("target.json").toPath()
        Files.write(target, "{\"outside\":1}".toByteArray(Charsets.UTF_8))
        Files.delete(file)

        try {
            Files.createSymbolicLink(file, target)
        } catch (exception: Exception) {
            Assume.assumeNoException(exception)
            return
        }

        assertThrows(LocalStorageException::class.java) {
            storage.get(partition)
        }
        assertThrows(LocalStorageException::class.java) {
            storage.set(partition, testObject("b" to JsonPrimitive(2)))
        }
        assertEquals(
            "{\"outside\":1}",
            Files.readAllBytes(target).toString(Charsets.UTF_8),
        )
    }

    @Test
    fun extensionIdCannotEscapeItsPartition() {
        val invalid = listOf(
            "",
            ".",
            "..",
            "../escape",
            "..\\escape",
            "a/b",
            "a\\b",
            "a.b",
            "a b",
            "Uppercase",
            "a".repeat(129),
        )
        for (value in invalid) {
            assertThrows(IllegalArgumentException::class.java) {
                StoragePartition(profile, value)
            }
        }

        assertEquals("extension-a", StoragePartition(profile, "extension-a").extensionId)
    }

    @Test
    fun purgeExtensionDeletesOnlyThatExtensionInEveryProfile() {
        val sameExtensionOtherProfile = StoragePartition(otherProfile, "extension-a")
        val otherExtensionSameProfile = StoragePartition(profile, "extension-b")

        storage.set(partition, testObject("value" to JsonPrimitive(1)))
        storage.set(sameExtensionOtherProfile, testObject("value" to JsonPrimitive(2)))
        storage.set(otherExtensionSameProfile, testObject("value" to JsonPrimitive(3)))

        storage.purgeExtension("extension-a")

        assertEquals(emptyObject(), storage.get(partition))
        assertEquals(emptyObject(), storage.get(sameExtensionOtherProfile))
        assertEquals(
            testObject("value" to JsonPrimitive(3)),
            storage.get(otherExtensionSameProfile),
        )
        assertTrue(Files.notExists(storageDirectory(root, partition)))
        assertTrue(Files.notExists(storageDirectory(root, sameExtensionOtherProfile)))
        assertTrue(Files.exists(storageFilePath(root, otherExtensionSameProfile)))

        val reopened = LocalStorage(root)
        assertEquals(emptyObject(), reopened.get(partition))
        assertEquals(emptyObject(), reopened.get(sameExtensionOtherProfile))
        assertEquals(
            testObject("value" to JsonPrimitive(3)),
            reopened.get(otherExtensionSameProfile),
        )
    }

    @Test
    fun purgeRejectsInvalidExtensionIds() {
        assertThrows(IllegalArgumentException::class.java) {
            storage.purgeExtension("../escape")
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.purgeExtension("Uppercase")
        }
        assertThrows(IllegalArgumentException::class.java) {
            storage.purgeExtension("")
        }
    }

    @Test
    fun purgeDoesNotFollowSymlinkedProfileDirectories() {
        val outside = temporary.newFolder("outside-root").toPath()
        val outsideExtension = Files.createDirectories(outside.resolve(partition.directoryName))
        val outsideFile = outsideExtension.resolve("storage.json")
        Files.write(outsideFile, "{\"outside\":1}".toByteArray(Charsets.UTF_8))

        try {
            Files.createSymbolicLink(root.resolve(profile.toString()), outside)
        } catch (exception: Exception) {
            Assume.assumeNoException(exception)
            return
        }

        storage.purgeExtension("extension-a")

        assertTrue(Files.exists(outsideFile))
    }

    @Test
    fun purgeDeletesASymlinkedExtensionEntryWithoutFollowingIt() {
        val outside = temporary.newFolder("outside-extension").toPath()
        val outsideFile = outside.resolve("keep.json")
        Files.write(outsideFile, "{\"outside\":1}".toByteArray(Charsets.UTF_8))

        val profileDirectory = Files.createDirectory(root.resolve(profile.toString()))
        try {
            Files.createSymbolicLink(
                profileDirectory.resolve(partition.directoryName),
                outside,
            )
        } catch (exception: Exception) {
            Assume.assumeNoException(exception)
            return
        }

        storage.purgeExtension("extension-a")

        assertTrue(Files.exists(outsideFile))
        assertTrue(Files.notExists(profileDirectory.resolve(partition.directoryName)))
    }

    @Test
    fun quotaMustBePositive() {
        assertThrows(IllegalArgumentException::class.java) {
            LocalStorage(root, quotaBytes = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalStorage(root, quotaBytes = -1)
        }
    }
}
