package dev.cem.runtime.storage

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalStorageConcurrencyTest {
    @Rule
    @JvmField
    val temporary = TemporaryFolder()

    private val profile = UUID.fromString("77777777-7777-4777-8777-777777777777")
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
    fun concurrentDistinctWritesAreNotLost() {
        val threadCount = 8
        val writesPerThread = 20
        val pool = Executors.newFixedThreadPool(threadCount)
        val start = CountDownLatch(1)

        try {
            val tasks = (0 until threadCount).map { thread ->
                pool.submit {
                    start.await()
                    for (index in 0 until writesPerThread) {
                        storage.set(
                            partition,
                            testObject("key-$thread-$index" to JsonPrimitive(index)),
                        )
                    }
                }
            }
            start.countDown()
            for (task in tasks) {
                task.get(60, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }

        val all = storage.get(partition)
        assertEquals(threadCount * writesPerThread, all.size)
        assertEquals(
            all,
            LocalStorage(root).get(partition),
        )
        val onDisk = Files.readAllBytes(storageFilePath(root, partition)).toString(Charsets.UTF_8)
        assertTrue(Json.parseToJsonElement(onDisk) is JsonObject)
    }

    @Test
    fun concurrentReadersOnlyObserveCompleteDocuments() {
        val writeCount = 80
        storage.set(partition, testObject("counter" to JsonPrimitive(0)))

        val pool = Executors.newFixedThreadPool(5)
        try {
            val writer = pool.submit {
                for (value in 1..writeCount) {
                    storage.set(partition, testObject("counter" to JsonPrimitive(value)))
                }
            }
            val readers = (0 until 4).map {
                pool.submit {
                    repeat(200) {
                        val value = storage.get(partition, JsonPrimitive("counter"))["counter"]
                        assertTrue(value is JsonPrimitive)
                        val number = (value as JsonPrimitive).intOrNull
                        assertTrue(number != null && number in 0..writeCount)
                    }
                }
            }

            writer.get(60, TimeUnit.SECONDS)
            for (reader in readers) {
                reader.get(60, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }

        assertEquals(
            testObject("counter" to JsonPrimitive(writeCount)),
            storage.get(partition),
        )
    }
}
