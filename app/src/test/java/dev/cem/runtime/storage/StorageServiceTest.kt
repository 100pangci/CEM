package dev.cem.runtime.storage

import java.nio.file.Files
import java.util.UUID
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageServiceTest {
    @get:Rule val temporary = TemporaryFolder()

    private val profile = UUID.fromString("33333333-3333-4333-8333-333333333333")
    private val partition = StoragePartition(profile, "extension-a")

    private fun service(): StorageService = StorageService(
        LocalStorage(Files.createDirectories(temporary.root.toPath().resolve("data"))),
    )

    @Test
    fun sessionDefaultsToTrustedContextsAndLocalAllowsUntrustedContexts() {
        val storage = service()
        assertTrue(storage.allows(StorageArea.LOCAL, partition, trustedContext = false))
        assertFalse(storage.allows(StorageArea.SESSION, partition, trustedContext = false))
        assertTrue(storage.allows(StorageArea.SESSION, partition, trustedContext = true))
        assertThrows(StorageAccessDeniedException::class.java) {
            storage.requireAccess(StorageArea.SESSION, partition, trustedContext = false)
        }
    }

    @Test
    fun sessionAccessLevelIsPerPartitionAndCanBeWidened() {
        val storage = service()
        val other = StoragePartition(profile, "extension-b")
        storage.setAccessLevel(
            StorageArea.SESSION,
            partition,
            StorageAccessLevel.TRUSTED_AND_UNTRUSTED_CONTEXTS,
        )
        assertTrue(storage.allows(StorageArea.SESSION, partition, trustedContext = false))
        assertFalse(storage.allows(StorageArea.SESSION, other, trustedContext = false))

        storage.setAccessLevel(StorageArea.SESSION, partition, StorageAccessLevel.TRUSTED_CONTEXTS)
        assertFalse(storage.allows(StorageArea.SESSION, partition, trustedContext = false))
    }

    @Test
    fun localRestrictionIsNotAcceptedWithoutPersistentBacking() {
        val storage = service()
        assertThrows(IllegalArgumentException::class.java) {
            storage.setAccessLevel(
                StorageArea.LOCAL,
                partition,
                StorageAccessLevel.TRUSTED_CONTEXTS,
            )
        }
    }

    @Test
    fun localAndSessionDataRemainSeparate() {
        val storage = service()
        storage.set(StorageArea.LOCAL, partition, testObject("value" to JsonPrimitive("local")))
        storage.set(StorageArea.SESSION, partition, testObject("value" to JsonPrimitive("session")))

        assertEquals(
            testObject("value" to JsonPrimitive("local")),
            storage.get(StorageArea.LOCAL, partition),
        )
        assertEquals(
            testObject("value" to JsonPrimitive("session")),
            storage.get(StorageArea.SESSION, partition),
        )

        storage.clearSessionData()
        assertEquals(emptyObject(), storage.get(StorageArea.SESSION, partition))
        assertEquals(
            testObject("value" to JsonPrimitive("local")),
            storage.get(StorageArea.LOCAL, partition),
        )
    }

    @Test
    fun purgeExtensionClearsBothAreasAndAccessLevels() {
        val storage = service()
        storage.set(StorageArea.LOCAL, partition, testObject("value" to JsonPrimitive(1)))
        storage.set(StorageArea.SESSION, partition, testObject("value" to JsonPrimitive(2)))
        storage.setAccessLevel(
            StorageArea.SESSION,
            partition,
            StorageAccessLevel.TRUSTED_AND_UNTRUSTED_CONTEXTS,
        )

        storage.purgeExtension("extension-a")
        assertEquals(emptyObject(), storage.get(StorageArea.LOCAL, partition))
        assertEquals(emptyObject(), storage.get(StorageArea.SESSION, partition))
        assertFalse(storage.allows(StorageArea.SESSION, partition, trustedContext = false))
    }
}
