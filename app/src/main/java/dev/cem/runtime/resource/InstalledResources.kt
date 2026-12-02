package dev.cem.runtime.resource

import dev.cem.contract.InstallationRef
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.manifest.MatchPattern
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Builds an authorizer snapshot from the existing install owner, not another registry. */
internal fun InstalledExtension.resourceSnapshot(): ResourceManager.Snapshot? {
    if (!enabled || manifest.manifestVersion != 3) return null
    val rules = mutableListOf<ResourceManager.PublicRule>()
    val groups = manifestJson["web_accessible_resources"] as? JsonArray
    for (group in groups.orEmpty()) {
        val rule = group as? JsonObject ?: continue
        // Dynamic URLs and cross-extension principals require a host backend. Never fall back to
        // static URLs or silently ignore a constraint on a group we don't support.
        if (rule.keys.any { it !in WAR_KEYS } || rule["use_dynamic_url"]?.let { it != JsonPrimitive(false) } == true) continue
        val rawOrigins = (rule["matches"] as? JsonArray) ?: continue
        val origins = rawOrigins.mapNotNull {
            it.text()?.takeIf { pattern -> pattern.endsWith("/*") }?.let { pattern -> MatchPattern.parseOrNull(pattern) }
        }
        if (origins.isEmpty() || origins.size != rawOrigins.size) continue
        val resources = (rule["resources"] as? JsonArray) ?: continue
        val globs = resources.mapNotNull { value ->
            val path = value.text() ?: return@mapNotNull null
            try { ResourceManager.ResourceGlob(path) } catch (_: IllegalArgumentException) { null }
        }
        if (globs.size != resources.size || rules.size + globs.size > MAX_RULES) continue
        rules.addAll(globs.map { ResourceManager.PublicRule(it, origins) })
    }
    val csp = (manifestJson["content_security_policy"] as? JsonObject)?.get("extension_pages")?.text()
    return ResourceManager.Snapshot(InstallationRef(identity, generation), rules, csp) { path, bytes ->
        readResource(path, bytes.toLong())
    }
}

private val WAR_KEYS = setOf("resources", "matches", "use_dynamic_url")
private const val MAX_RULES = 512
private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
