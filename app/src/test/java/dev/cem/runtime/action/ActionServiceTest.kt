package dev.cem.runtime.action

import dev.cem.runtime.storage.StoragePartition
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionServiceTest {
    private val profile = UUID.fromString("44444444-4444-4444-8444-444444444444")
    private val partition = StoragePartition(profile, "extension-a")
    private val other = StoragePartition(profile, "extension-b")

    @Test
    fun exposesChromeDefaultsUntilStateIsSet() {
        val service = ActionService()
        assertEquals("", service.badgeText(partition))
        assertEquals(ActionColor.TRANSPARENT, service.badgeBackgroundColor(partition))
        assertEquals(ActionColor.TRANSPARENT, service.badgeTextColor(partition))
        assertNull(service.titleOrNull(partition))
        assertNull(service.popupOrNull(partition))
        assertNull(service.icon(partition))
        assertTrue(service.isEnabled(partition))
    }

    @Test
    fun stateIsPerProfileAndExtension() {
        val service = ActionService()
        service.setBadgeText(partition, "5")
        service.setTitle(partition, "Counter")
        service.setPopup(partition, "popup.html")
        service.setEnabled(partition, false)
        service.setBadgeBackgroundColor(partition, ActionColor(1, 2, 3, 4))

        assertEquals("5", service.badgeText(partition))
        assertEquals("Counter", service.titleOrNull(partition))
        assertEquals("popup.html", service.popupOrNull(partition))
        assertEquals(false, service.isEnabled(partition))
        assertEquals(ActionColor(1, 2, 3, 4), service.badgeBackgroundColor(partition))

        assertEquals("", service.badgeText(other))
        assertNull(service.titleOrNull(other))
        assertTrue(service.isEnabled(other))
    }

    @Test
    fun iconsAreValidated() {
        val service = ActionService()
        service.setIcon(partition, ActionIcon.Single("icons/action.png"))
        assertEquals(ActionIcon.Single("icons/action.png"), service.icon(partition))

        service.setIcon(
            partition,
            ActionIcon.Sized(mapOf("16" to "icons/16.png", "32" to "icons/32.png")),
        )
        assertEquals(
            ActionIcon.Sized(mapOf("16" to "icons/16.png", "32" to "icons/32.png")),
            service.icon(partition),
        )

        assertThrows(IllegalArgumentException::class.java) {
            service.setIcon(partition, ActionIcon.Sized(mapOf("abc" to "icon.png")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.setIcon(partition, ActionIcon.Single("../escape.png"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.setIcon(partition, ActionIcon.Single("/absolute.png"))
        }
    }

    @Test
    fun clearExtensionDropsOnlyThatExtension() {
        val service = ActionService()
        service.setBadgeText(partition, "a")
        service.setBadgeText(other, "b")
        service.clearExtension("extension-a")
        assertEquals("", service.badgeText(partition))
        assertEquals("b", service.badgeText(other))
    }

    @Test
    fun parsesHexRgbAndArrayColors() {
        assertEquals(ActionColor(255, 0, 0, 255), ActionColor.parse(JsonPrimitive("#F00")))
        assertEquals(ActionColor(255, 0, 0, 128), ActionColor.parse(JsonPrimitive("#FF000080")))
        assertEquals(
            ActionColor(1, 2, 3, 255),
            ActionColor.parse(JsonPrimitive("rgb(1, 2, 3)")),
        )
        assertEquals(
            ActionColor(1, 2, 3, 128),
            ActionColor.parse(JsonPrimitive("rgba(1, 2, 3, 0.5)")),
        )
        assertEquals(
            ActionColor(9, 8, 7, 6),
            ActionColor.parse(
                JsonArray(
                    listOf(
                        JsonPrimitive(9),
                        JsonPrimitive(8),
                        JsonPrimitive(7),
                        JsonPrimitive(6),
                    ),
                ),
            ),
        )
        assertEquals(
            ActionColor(9, 8, 7, 6),
            ActionColor(9, 8, 7, 6).toJsonArray().let { ActionColor.parse(it) },
        )
    }

    @Test
    fun rejectsUnsupportedCssColors() {
        assertThrows(IllegalArgumentException::class.java) {
            ActionColor.parse(JsonPrimitive("tomato"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ActionColor.parse(JsonPrimitive("#12"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ActionColor.parse(JsonArray(listOf(JsonPrimitive(256), JsonPrimitive(0), JsonPrimitive(0), JsonPrimitive(0))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ActionColor.parse(JsonPrimitive("#GGG"))
        }
    }
}
