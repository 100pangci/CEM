package dev.cem.runtime.storage

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal fun testObject(vararg pairs: Pair<String, JsonElement>): JsonObject {
    val values = LinkedHashMap<String, JsonElement>()
    for ((key, value) in pairs) values[key] = value
    return JsonObject(values)
}

internal fun testArray(vararg values: JsonElement): JsonArray = JsonArray(values.toList())

internal fun emptyObject(): JsonObject = JsonObject(emptyMap())

internal fun storageFilePath(root: Path, partition: StoragePartition): Path =
    root.resolve(partition.profileId.toString())
        .resolve(partition.directoryName)
        .resolve("storage.json")

internal fun storageDirectory(root: Path, partition: StoragePartition): Path =
    root.resolve(partition.profileId.toString()).resolve(partition.directoryName)

internal fun listNames(path: Path): List<String> =
    Files.list(path).use { stream -> stream.toList() }.map { it.fileName.toString() }.sorted()
