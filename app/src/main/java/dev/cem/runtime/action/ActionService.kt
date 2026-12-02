package dev.cem.runtime.action

import dev.cem.runtime.storage.StoragePartition

internal sealed interface ActionIcon {
    /** Chrome's `details.path = "foo"`: one image for any requested scale. */
    data class Single(val path: String) : ActionIcon

    /** Chrome's `details.path = {"16": "foo", ...}`. */
    data class Sized(val paths: Map<String, String>) : ActionIcon
}

/**
 * In-memory Chrome action state for one runtime session.
 *
 * State is scoped by profile and extension, matching Chrome's per-profile action store. It resets
 * when the runtime closes, and callers must drop it on update/uninstall via [clearExtension].
 * Tab-scoped state is intentionally not modeled: CEM has no trusted tab identity yet, and the
 * route layer rejects `tabId` rather than silently applying a change globally.
 */
internal class ActionService {
    private data class State(
        var badgeText: String = "",
        var badgeBackgroundColor: ActionColor? = null,
        var badgeTextColor: ActionColor? = null,
        var title: String? = null,
        var popup: String? = null,
        var icon: ActionIcon? = null,
        var enabled: Boolean = true,
    )

    private val states = HashMap<StoragePartition, State>()

    @Synchronized
    fun setBadgeText(partition: StoragePartition, text: String) {
        require(text.length <= MAX_BADGE_TEXT_CHARS) { "badge text is too long" }
        state(partition).badgeText = text
    }

    @Synchronized
    fun badgeText(partition: StoragePartition): String = state(partition).badgeText

    @Synchronized
    fun setBadgeBackgroundColor(partition: StoragePartition, color: ActionColor) {
        state(partition).badgeBackgroundColor = color
    }

    @Synchronized
    fun badgeBackgroundColor(partition: StoragePartition): ActionColor =
        state(partition).badgeBackgroundColor ?: ActionColor.TRANSPARENT

    @Synchronized
    fun setBadgeTextColor(partition: StoragePartition, color: ActionColor) {
        state(partition).badgeTextColor = color
    }

    @Synchronized
    fun badgeTextColor(partition: StoragePartition): ActionColor =
        state(partition).badgeTextColor ?: ActionColor.TRANSPARENT

    @Synchronized
    fun setTitle(partition: StoragePartition, title: String) {
        require(title.length <= MAX_TITLE_CHARS) { "title is too long" }
        state(partition).title = title
    }

    /** Null means the manifest's `action.default_title` still applies. */
    @Synchronized
    fun titleOrNull(partition: StoragePartition): String? = state(partition).title

    @Synchronized
    fun setPopup(partition: StoragePartition, popup: String) {
        require(popup.length <= MAX_POPUP_CHARS) { "popup path is too long" }
        state(partition).popup = popup
    }

    /** Null means the manifest's `action.default_popup` still applies. */
    @Synchronized
    fun popupOrNull(partition: StoragePartition): String? = state(partition).popup

    @Synchronized
    fun setIcon(partition: StoragePartition, icon: ActionIcon) {
        when (icon) {
            is ActionIcon.Single -> requireValidIconPath(icon.path)
            is ActionIcon.Sized -> {
                require(icon.paths.isNotEmpty()) { "at least one icon path is required" }
                require(icon.paths.size <= MAX_ICON_PATHS) { "too many icon paths" }
                for ((size, path) in icon.paths) {
                    val numericSize = size.toIntOrNull()
                    require(numericSize != null && numericSize in MIN_ICON_SIZE..MAX_ICON_SIZE) {
                        "icon size must be an integer in $MIN_ICON_SIZE..$MAX_ICON_SIZE"
                    }
                    requireValidIconPath(path)
                }
            }
        }
        state(partition).icon = icon
    }

    @Synchronized
    fun icon(partition: StoragePartition): ActionIcon? = state(partition).icon

    @Synchronized
    fun setEnabled(partition: StoragePartition, enabled: Boolean) {
        state(partition).enabled = enabled
    }

    @Synchronized
    fun isEnabled(partition: StoragePartition): Boolean = state(partition).enabled

    @Synchronized
    fun clearExtension(extensionId: String) {
        states.keys.removeAll { it.extensionId == extensionId }
    }

    private fun state(partition: StoragePartition): State =
        states.getOrPut(partition) { State() }

    private fun requireValidIconPath(path: String) {
        require(path.isNotEmpty() && path.length <= MAX_ICON_PATH_CHARS) { "invalid icon path" }
        require(path.none { it.isISOControl() }) { "invalid icon path" }
        require(!path.startsWith('/') && '\\' !in path) { "icon path must be relative" }
        require(path.split('/').none { it == ".." }) { "icon path must not traverse directories" }
    }

    private companion object {
        const val MAX_BADGE_TEXT_CHARS = 4_096
        const val MAX_TITLE_CHARS = 4_096
        const val MAX_POPUP_CHARS = 8_192
        const val MAX_ICON_PATHS = 32
        const val MAX_ICON_PATH_CHARS = 2_048
        const val MIN_ICON_SIZE = 1
        const val MAX_ICON_SIZE = 512
    }
}
