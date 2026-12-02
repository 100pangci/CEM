package dev.cem.runtime.contextmenus

import dev.cem.runtime.storage.StoragePartition
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal enum class MenuItemType(val wireName: String) {
    NORMAL("normal"),
    CHECKBOX("checkbox"),
    RADIO("radio"),
    SEPARATOR("separator");

    companion object {
        fun fromWireName(value: String): MenuItemType? =
            entries.firstOrNull { it.wireName == value }
    }
}

/**
 * Host-independent context-menu declaration. IDs keep their original JSON type (string or integer)
 * because Chrome exposes them back through `onClicked`.
 */
internal data class ContextMenuItem(
    val id: JsonPrimitive,
    val idKey: String,
    val parentIdKey: String?,
    val parentId: JsonPrimitive?,
    val title: String?,
    val type: MenuItemType,
    val contexts: List<String>,
    val checked: Boolean?,
    val enabled: Boolean,
    val visible: Boolean,
    val documentUrlPatterns: List<String>,
    val targetUrlPatterns: List<String>,
)

/** A per-extension menu table is full. */
internal class ContextMenusLimitExceededException :
    IllegalStateException("too many context menu items for this extension")

/**
 * Chrome `contextMenus` declaration state.
 *
 * Menu display and click delivery require a host browser UI backend; this service only implements
 * the validated, per-profile item tree the host consumes. It never reports a click itself.
 * Tab/document matching remains the host's responsibility; pattern strings are preserved exactly
 * and are not reinterpreted by CEM's restricted content-script matcher.
 */
internal class ContextMenusService {
    private data class ParsedId(val key: String, val id: JsonPrimitive)
    private class PartitionState {
        val items = LinkedHashMap<String, ContextMenuItem>()
        var nextNumericId: Long = 1
    }

    private val states = HashMap<StoragePartition, PartitionState>()

    @Synchronized
    fun create(partition: StoragePartition, properties: JsonObject): JsonPrimitive {
        val state = state(partition)
        if (state.items.size >= MAX_ITEMS) throw ContextMenusLimitExceededException()

        val id = properties["id"]?.takeIf { it !is JsonNull }?.let(::parseId) ?: autoId(state)
        if (state.items.containsKey(id.key)) {
            throw IllegalArgumentException("a context menu item with this id already exists")
        }

        val type = parseType(properties["type"])
        val title = parseTitle(properties["title"], type, required = true)
        val contexts = parseContexts(properties["contexts"], useDefault = true)
        val checked = parseChecked(properties["checked"], type)
        val enabled = parseBooleanDefault(properties["enabled"], true, "enabled")
        val visible = parseBooleanDefault(properties["visible"], true, "visible")
        val parent = properties["parentId"]?.takeIf { it !is JsonNull }?.let(::parseId)
        if (parent != null) {
            val parentItem = state.items[parent.key]
                ?: throw IllegalArgumentException("parentId does not identify an existing item")
            if (parentItem.type == MenuItemType.SEPARATOR) {
                throw IllegalArgumentException("a separator cannot be a parent item")
            }
            if (depthOf(state, parentItem.idKey) >= MAX_DEPTH) {
                throw IllegalArgumentException("context menu nesting exceeds $MAX_DEPTH levels")
            }
        }
        val documentUrlPatterns = parsePatterns(properties["documentUrlPatterns"], "documentUrlPatterns")
        val targetUrlPatterns = parsePatterns(properties["targetUrlPatterns"], "targetUrlPatterns")

        state.items[id.key] = ContextMenuItem(
            id = id.id,
            idKey = id.key,
            parentIdKey = parent?.key,
            parentId = parent?.id,
            title = title,
            type = type,
            contexts = contexts,
            checked = checked,
            enabled = enabled,
            visible = visible,
            documentUrlPatterns = documentUrlPatterns,
            targetUrlPatterns = targetUrlPatterns,
        )
        return id.id
    }

    @Synchronized
    fun update(partition: StoragePartition, idElement: JsonElement, properties: JsonObject) {
        val state = state(partition)
        val id = parseId(idElement)
        val current = state.items[id.key]
            ?: throw IllegalArgumentException("context menu item does not exist")
        var updated = current

        properties["type"]?.takeIf { it !is JsonNull }?.let { element ->
            val type = parseType(element)
            if (type != current.type) {
                throw IllegalArgumentException("context menu item type cannot be changed")
            }
        }

        if (properties.containsKey("title")) {
            updated = updated.copy(title = parseTitle(properties["title"], current.type, required = false))
        }
        if (properties.containsKey("contexts")) {
            updated = updated.copy(contexts = parseContexts(properties["contexts"], useDefault = false))
        }
        if (properties.containsKey("checked")) {
            if (current.type !in setOf(MenuItemType.CHECKBOX, MenuItemType.RADIO)) {
                throw IllegalArgumentException("checked is only valid for checkbox and radio items")
            }
            updated = updated.copy(checked = parseChecked(properties["checked"], current.type, required = true))
        }
        if (properties.containsKey("enabled")) {
            updated = updated.copy(enabled = parseBooleanDefault(properties["enabled"], true, "enabled"))
        }
        if (properties.containsKey("visible")) {
            updated = updated.copy(visible = parseBooleanDefault(properties["visible"], true, "visible"))
        }
        if (properties.containsKey("documentUrlPatterns")) {
            updated = updated.copy(
                documentUrlPatterns = parsePatterns(
                    properties["documentUrlPatterns"],
                    "documentUrlPatterns",
                ),
            )
        }
        if (properties.containsKey("targetUrlPatterns")) {
            updated = updated.copy(
                targetUrlPatterns = parsePatterns(
                    properties["targetUrlPatterns"],
                    "targetUrlPatterns",
                ),
            )
        }
        if (properties.containsKey("parentId")) {
            val parent = when (val value = properties["parentId"]) {
                null, is JsonNull -> null
                else -> parseId(value)
            }
            if (parent != null) {
                if (parent.key == current.idKey) {
                    throw IllegalArgumentException("an item cannot be its own parent")
                }
                val parentItem = state.items[parent.key]
                    ?: throw IllegalArgumentException("parentId does not identify an existing item")
                if (parentItem.type == MenuItemType.SEPARATOR) {
                    throw IllegalArgumentException("a separator cannot be a parent item")
                }
                if (isDescendant(state, candidate = parent.key, ancestor = current.idKey)) {
                    throw IllegalArgumentException("an item cannot be moved below its own descendant")
                }
                if (depthOf(state, parent.key) + 1 + subtreeDepth(state, current.idKey) > MAX_DEPTH) {
                    throw IllegalArgumentException("context menu nesting exceeds $MAX_DEPTH levels")
                }
            }
            updated = updated.copy(parentIdKey = parent?.key, parentId = parent?.id)
        }

        state.items[current.idKey] = updated
    }

    @Synchronized
    fun remove(partition: StoragePartition, idElement: JsonElement) {
        val state = state(partition)
        val id = parseId(idElement)
        if (!state.items.containsKey(id.key)) {
            throw IllegalArgumentException("context menu item does not exist")
        }
        val removed = mutableSetOf(id.key)
        var changed: Boolean
        do {
            changed = false
            for (item in state.items.values.toList()) {
                if (item.parentIdKey != null && item.parentIdKey in removed && item.idKey !in removed) {
                    removed += item.idKey
                    changed = true
                }
            }
        } while (changed)
        for (key in removed) state.items.remove(key)
        if (state.items.isEmpty()) states.remove(partition)
    }

    @Synchronized
    fun removeAll(partition: StoragePartition) {
        states.remove(partition)
    }

    /** Snapshot for the host UI backend that displays and dispatches menu clicks. */
    @Synchronized
    fun items(partition: StoragePartition): List<ContextMenuItem> =
        states[partition]?.items?.values?.toList().orEmpty()

    @Synchronized
    fun clearExtension(extensionId: String) {
        states.keys.removeAll { it.extensionId == extensionId }
    }

    private fun state(partition: StoragePartition): PartitionState =
        states.getOrPut(partition) { PartitionState() }

    private fun autoId(state: PartitionState): ParsedId {
        while (true) {
            val number = state.nextNumericId++
            val key = "n:$number"
            if (!state.items.containsKey(key)) return ParsedId(key, JsonPrimitive(number))
        }
    }

    private fun parseId(element: JsonElement): ParsedId {
        val primitive = element as? JsonPrimitive
            ?: throw IllegalArgumentException("id must be a string or an integer")
        if (primitive.isString) {
            val value = primitive.content
            require(value.length in 1..MAX_ID_CHARS) { "id is empty or too long" }
            require(value.none { it.isISOControl() }) { "id must not contain control characters" }
            return ParsedId("s:$value", primitive)
        }
        val number = primitive.content.toLongOrNull()
            ?: throw IllegalArgumentException("numeric ids must be integers")
        require(number >= 0) { "numeric ids must be non-negative" }
        return ParsedId("n:$number", JsonPrimitive(number))
    }

    private fun parseType(element: JsonElement?): MenuItemType {
        if (element == null || element is JsonNull) return MenuItemType.NORMAL
        val value = element.stringValue()
            ?: throw IllegalArgumentException("type must be a string")
        return MenuItemType.fromWireName(value)
            ?: throw IllegalArgumentException("unsupported context menu item type")
    }

    private fun parseTitle(element: JsonElement?, type: MenuItemType, required: Boolean): String? {
        if (type == MenuItemType.SEPARATOR) {
            // Chrome ignores a separator title; accept a string but never store or display it.
            if (element != null && element !is JsonNull && element.stringValue() == null) {
                throw IllegalArgumentException("title must be a string")
            }
            return null
        }
        if (element == null || element is JsonNull) {
            if (required) throw IllegalArgumentException("title is required for this item type")
            return null
        }
        val title = element.stringValue()
            ?: throw IllegalArgumentException("title must be a string")
        require(title.isNotEmpty()) { "title must not be empty" }
        require(title.length <= MAX_TITLE_CHARS) { "title is too long" }
        return title
    }

    private fun parseContexts(element: JsonElement?, useDefault: Boolean): List<String> {
        if (element == null || element is JsonNull) {
            return if (useDefault) listOf("page") else throw IllegalArgumentException("contexts must be an array")
        }
        val array = element as? JsonArray
            ?: throw IllegalArgumentException("contexts must be an array")
        require(array.isNotEmpty()) { "contexts must not be empty" }
        require(array.size <= MAX_CONTEXTS) { "too many contexts" }
        val contexts = LinkedHashSet<String>()
        for ((index, value) in array.withIndex()) {
            val context = value.stringValue()
                ?: throw IllegalArgumentException("contexts[$index] must be a string")
            require(context in CONTEXT_TYPES) { "unsupported context: $context" }
            contexts += context
        }
        return contexts.toList()
    }

    private fun parseChecked(
        element: JsonElement?,
        type: MenuItemType,
        required: Boolean = false,
    ): Boolean? {
        if (type !in setOf(MenuItemType.CHECKBOX, MenuItemType.RADIO)) {
            if (element != null && element !is JsonNull) {
                throw IllegalArgumentException("checked is only valid for checkbox and radio items")
            }
            return null
        }
        if (element == null || element is JsonNull) {
            return if (required) throw IllegalArgumentException("checked must be a boolean") else false
        }
        return booleanValue(element)
            ?: throw IllegalArgumentException("checked must be a boolean")
    }

    private fun parseBooleanDefault(element: JsonElement?, default: Boolean, name: String): Boolean {
        if (element == null || element is JsonNull) return default
        return booleanValue(element) ?: throw IllegalArgumentException("$name must be a boolean")
    }

    private fun parsePatterns(element: JsonElement?, name: String): List<String> {
        if (element == null || element is JsonNull) return emptyList()
        val array = element as? JsonArray
            ?: throw IllegalArgumentException("$name must be an array of strings")
        require(array.size <= MAX_PATTERNS) { "$name contains too many patterns" }
        return array.mapIndexed { index, value ->
            val pattern = value.stringValue()
                ?: throw IllegalArgumentException("$name[$index] must be a string")
            require(pattern.length in 1..MAX_PATTERN_CHARS) { "$name[$index] is empty or too long" }
            require(pattern.none { it.isISOControl() }) { "$name[$index] contains control characters" }
            pattern
        }
    }

    private fun depthOf(state: PartitionState, key: String): Int {
        var depth = 0
        var current = state.items[key]?.parentIdKey
        val visited = HashSet<String>()
        while (current != null) {
            if (!visited.add(current)) break
            depth += 1
            require(depth <= MAX_DEPTH) { "context menu nesting exceeds $MAX_DEPTH levels" }
            current = state.items[current]?.parentIdKey
        }
        return depth
    }

    private fun subtreeDepth(state: PartitionState, key: String): Int {
        var maximum = 0
        val frontier = ArrayDeque<Pair<String, Int>>()
        frontier.addLast(key to 0)
        while (frontier.isNotEmpty()) {
            val (current, depth) = frontier.removeFirst()
            maximum = maxOf(maximum, depth)
            for (item in state.items.values) {
                if (item.parentIdKey == current) frontier.addLast(item.idKey to depth + 1)
            }
        }
        return maximum
    }

    private fun isDescendant(state: PartitionState, candidate: String, ancestor: String): Boolean {
        var current = state.items[candidate]?.parentIdKey
        val visited = HashSet<String>()
        while (current != null) {
            if (current == ancestor) return true
            if (!visited.add(current)) return false
            current = state.items[current]?.parentIdKey
        }
        return false
    }

    private fun JsonElement.stringValue(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun booleanValue(element: JsonElement): Boolean? =
        (element as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()

    companion object {
        const val MAX_ITEMS: Int = 1_000
        const val MAX_DEPTH: Int = 8
        const val MAX_ID_CHARS: Int = 1_024
        const val MAX_TITLE_CHARS: Int = 4_096
        const val MAX_CONTEXTS: Int = 16
        const val MAX_PATTERNS: Int = 64
        const val MAX_PATTERN_CHARS: Int = 2_048
        val CONTEXT_TYPES: Set<String> = linkedSetOf(
            "all", "page", "frame", "selection", "link", "editable", "image", "video", "audio",
            "launcher", "browser_action", "page_action", "action", "tab",
        )
    }
}
