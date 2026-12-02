package dev.cem.runtime.contextmenus

import dev.cem.runtime.storage.StoragePartition
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextMenusServiceTest {
    private val profile = UUID.fromString("66666666-6666-4666-8666-666666666666")
    private val partition = StoragePartition(profile, "extension-a")
    private val other = StoragePartition(profile, "extension-b")

    @Test
    fun createAppliesChromeDefaultsAndReturnsTheId() {
        val service = ContextMenusService()
        val id = service.create(partition, buildJsonObject { put("title", "Search") })

        assertFalse(id.isString)
        assertEquals("1", id.content)
        val item = service.items(partition).single()
        assertEquals("Search", item.title)
        assertEquals(MenuItemType.NORMAL, item.type)
        assertEquals(listOf("page"), item.contexts)
        assertEquals(true, item.enabled)
        assertEquals(true, item.visible)
        assertEquals(null, item.checked)
        assertEquals(emptyList<String>(), item.documentUrlPatterns)
    }

    @Test
    fun explicitStringIdsAndCheckboxStateArePreserved() {
        val service = ContextMenusService()
        val id = service.create(
            partition,
            buildJsonObject {
                put("id", "toggle")
                put("title", "Enabled")
                put("type", "checkbox")
                put("checked", true)
                put("contexts", JsonArray(listOf(JsonPrimitive("page"), JsonPrimitive("selection"))))
            },
        )
        assertEquals("toggle", id.content)
        val item = service.items(partition).single()
        assertEquals(MenuItemType.CHECKBOX, item.type)
        assertEquals(true, item.checked)
        assertEquals(listOf("page", "selection"), item.contexts)
    }

    @Test
    fun separatorsIgnoreTitlesAndRejectChecked() {
        val service = ContextMenusService()
        val id = service.create(
            partition,
            buildJsonObject {
                put("title", "-")
                put("type", "separator")
            },
        )
        assertEquals(null, service.items(partition).single().title)

        assertThrows(IllegalArgumentException::class.java) {
            service.create(
                partition,
                buildJsonObject {
                    put("title", "Bad")
                    put("type", "separator")
                    put("checked", true)
                },
            )
        }
    }

    @Test
    fun validatesRequiredFieldsAndUniqueIds() {
        val service = ContextMenusService()
        assertThrows(IllegalArgumentException::class.java) {
            service.create(partition, buildJsonObject { put("type", "normal") })
        }
        service.create(partition, buildJsonObject { put("id", "same"); put("title", "One") })
        assertThrows(IllegalArgumentException::class.java) {
            service.create(partition, buildJsonObject { put("id", "same"); put("title", "Two") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.create(
                partition,
                buildJsonObject { put("title", "Bad"); put("checked", true) },
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.create(
                partition,
                buildJsonObject { put("title", "Bad"); put("contexts", JsonArray(emptyList())) },
            )
        }
    }

    @Test
    fun removeDropsDescendantsAndUpdateRejectsCycles() {
        val service = ContextMenusService()
        service.create(partition, buildJsonObject { put("id", "parent"); put("title", "Parent") })
        service.create(
            partition,
            buildJsonObject {
                put("id", "child")
                put("title", "Child")
                put("parentId", "parent")
            },
        )
        service.create(
            partition,
            buildJsonObject {
                put("id", "grandchild")
                put("title", "Grandchild")
                put("parentId", "child")
            },
        )
        assertEquals(3, service.items(partition).size)

        assertThrows(IllegalArgumentException::class.java) {
            service.update(
                partition,
                JsonPrimitive("parent"),
                buildJsonObject { put("parentId", "grandchild") },
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.update(
                partition,
                JsonPrimitive("parent"),
                buildJsonObject { put("type", "checkbox") },
            )
        }

        service.update(
            partition,
            JsonPrimitive("child"),
            buildJsonObject {
                put("title", "Renamed")
                put("contexts", JsonArray(listOf(JsonPrimitive("link"))))
            },
        )
        val child = service.items(partition).single { it.idKey == "s:child" }
        assertEquals("Renamed", child.title)
        assertEquals(listOf("link"), child.contexts)

        service.remove(partition, JsonPrimitive("parent"))
        assertTrue(service.items(partition).isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            service.remove(partition, JsonPrimitive("parent"))
        }
    }

    @Test
    fun removeAllAndPurgeAreScoped() {
        val service = ContextMenusService()
        service.create(partition, buildJsonObject { put("title", "A") })
        service.create(other, buildJsonObject { put("title", "B") })

        service.removeAll(partition)
        assertTrue(service.items(partition).isEmpty())
        assertEquals(1, service.items(other).size)

        service.clearExtension("extension-b")
        assertTrue(service.items(other).isEmpty())
    }

    @Test
    fun itemTablesArePerProfileAndExtension() {
        val service = ContextMenusService()
        service.create(partition, buildJsonObject { put("title", "First") })
        service.create(other, buildJsonObject { put("title", "Second") })
        assertEquals(listOf("First"), service.items(partition).map { it.title })
        assertEquals(listOf("Second"), service.items(other).map { it.title })
    }

    @Test
    fun urlPatternsArePreservedForTheHost() {
        val service = ContextMenusService()
        service.create(
            partition,
            buildJsonObject {
                put("title", "Patterns")
                put(
                    "documentUrlPatterns",
                    JsonArray(listOf(JsonPrimitive("https://*/docs/*"), JsonPrimitive("<all_urls>"))),
                )
                put("targetUrlPatterns", JsonArray(listOf(JsonPrimitive("https://example.com/*"))))
            },
        )
        val item = service.items(partition).single()
        assertEquals(listOf("https://*/docs/*", "<all_urls>"), item.documentUrlPatterns)
        assertEquals(listOf("https://example.com/*"), item.targetUrlPatterns)
    }
}
