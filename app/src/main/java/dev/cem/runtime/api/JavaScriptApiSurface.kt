package dev.cem.runtime.api

import dev.cem.runtime.api.generated.GeneratedApiCatalog
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray

/** Host-supplied JS binding surface. A schema declaration is never sufficient to expose a method. */
internal object JavaScriptApiSurface {
    private val events by lazy {
        GeneratedApiCatalog.namespaces.values.flatMap { it.events }.mapTo(hashSetOf()) { it.fullName }
    }

    fun describe(methods: Collection<String>, deliveredEvents: Collection<String> = emptySet()): JsonObject =
        buildJsonObject {
            putJsonArray("methods") {
                methods.toSortedSet().forEach { wire ->
                    val method = GeneratedApiCatalog.method(schemaName(wire)) ?: return@forEach
                    // A synchronous extension API cannot use the asynchronous request bridge.
                    if (!method.async) return@forEach
                    val completion = method.returnsAsync
                    val max = method.parameters.count { it.type.kind != "callback" }
                    val min = method.parameters.count { !it.optional && it.type.kind != "callback" }
                    add(buildJsonArray {
                        add(wire)
                        add(min)
                        add(max)
                        add(completion?.kind == "undefined" && completion.parameters.isEmpty())
                    })
                }
            }
            putJsonArray("synchronous") {
                methods.toSortedSet().filter { it in synchronousMethods && GeneratedApiCatalog.method(it)?.async == false }
                    .forEach { add(it) }
            }
            putJsonArray("events") {
                deliveredEvents.toSortedSet().filter(events::contains).forEach { add(it) }
            }
        }

    private val synchronousMethods = setOf(
        "runtime.getManifest", "runtime.getVersion", "runtime.getURL", "i18n.getMessage", "i18n.getUILanguage",
    )

    fun schemaName(wire: String): String = when {
        wire.startsWith("storage.local.") || wire.startsWith("storage.session.") ->
            "storage.StorageArea.${wire.substringAfterLast('.')}"
        else -> wire
    }
}
