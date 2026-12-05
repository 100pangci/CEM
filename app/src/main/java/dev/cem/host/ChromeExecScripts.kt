package dev.cem.host

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * Pure script builders for the experimental module-side execution host.
 *
 * The host evaluates these strings through Chrome's own isolated-world entry point; nothing here
 * names a page, a site or an extension's behavior. Channel names are per endpoint token so two
 * installations in the same world cannot share a request queue by accident. The returned scripts
 * are bounded and contain only JSON-encoded data, never raw page-derived text in code position.
 */
internal object ChromeExecScripts {
    // The manager bounds one phase payload at 256 KiB; JSON string escaping can double that.
    const val MAX_SCRIPT_CHARS = 768 * 1024
    private val CHANNEL = Regex("[A-Za-z_$][A-Za-z0-9_$]{0,127}")

    /** One endpoint token maps to one stable global name; the token is not page-supplied. */
    fun channelFor(endpoint: String): String {
        val suffix = endpoint.filter { it.isLetterOrDigit() }.take(64)
        require(suffix.isNotEmpty())
        return "__cem_x_$suffix"
    }

    fun metadata(
        extensionId: String,
        manifestText: String,
        apiSurfaceJson: String,
        storageAllowed: Boolean,
    ): String {
        val surface = try {
            Json.parseToJsonElement(apiSurfaceJson)
        } catch (_: IllegalArgumentException) {
            null
        }
        return buildJsonObject {
            put("id", JsonPrimitive(extensionId))
            put("manifestText", JsonPrimitive(manifestText))
            put("storageAllowed", JsonPrimitive(storageAllowed))
            put("apiSurface", surface ?: JsonObject(emptyMap()))
        }.toString()
    }

    /**
     * Installs `content-api.js` for one endpoint and keeps its request channel in the closure of
     * the channel object. The receiver is the only event entry point the host will call back.
     */
    fun installScript(contentApi: String, metadataJson: String, channel: String): String {
        require(CHANNEL.matches(channel))
        return buildString {
            append("(() => {\n'use strict';\n")
            append("const install = (")
            append(contentApi)
            append(");\n")
            append("const channel = globalThis[")
            append(JsonPrimitive(channel))
            append("] = {\n")
            append("out: [], in: Object.create(null), next: 1, receiver: null,\n")
            append("deliver(seq, text) {\n")
            append("const done = this.in[seq];\n")
            append("if (typeof done === 'function') { delete this.in[seq]; done(text); }\n")
            append("}\n};\n")
            append("const request = wire => new Promise(resolve => {\n")
            append("const seq = channel.next++;\n")
            append("channel.in[seq] = resolve;\n")
            append("channel.out.push([seq, wire]);\n")
            append("});\n")
            append("channel.receiver = install(")
            append(metadataJson)
            append(", request);\n")
            append("channel.chrome = globalThis.chrome;\n")
            append("return true;\n})()")
        }
    }

    /**
     * Points `globalThis.chrome` at this installation's binding before each file. Files from
     * different installations can share one isolated world, so the world-global binding has to
     * be reselected per file. The page's main world cannot see this object.
     */
    fun bindScript(channel: String): String {
        require(CHANNEL.matches(channel))
        return """(() => {
const c = globalThis[${JsonPrimitive(channel)}];
if (!c || typeof c.chrome !== 'object') return 'NO_BINDING';
try { globalThis.chrome = c.chrome; return 'OK'; } catch (_) { return 'NO_BINDING'; }
})()"""
    }

    /**
     * Drains queued requests as a JSON array `[[seq, wire], ...]`. The value is returned as data,
     * not stringified: the host callback already JSON-encodes the script result.
     */
    fun drainScript(channel: String, maxItems: Int): String {
        require(CHANNEL.matches(channel))
        require(maxItems in 1..32)
        return """(() => {
const c = globalThis[${JsonPrimitive(channel)}];
if (!c || !Array.isArray(c.out)) return [];
return c.out.splice(0, $maxItems);
})()"""
    }

    /**
     * Delivers replies and events for one channel. [payloadJson] is a JSON literal with
     * `replies` (`[[seq, wire], ...]`) and `events` (`[[name, argsText], ...]`).
     */
    fun deliverScript(channel: String, payloadJson: String): String {
        require(CHANNEL.matches(channel))
        return """(() => {
const c = globalThis[${JsonPrimitive(channel)}];
if (!c) return '0';
const d = $payloadJson;
for (const row of d.replies) { try { c.deliver(row[0], row[1]); } catch (_) {} }
if (typeof c.receiver === 'function') {
for (const row of d.events) { try { c.receiver(row[0], row[1]); } catch (_) {} }
}
return '1';
})()"""
    }

    fun cleanupScript(channel: String): String {
        require(CHANNEL.matches(channel))
        return """(() => { try { delete globalThis[${JsonPrimitive(channel)}]; } catch (_) {} return '1'; })()"""
    }

    fun payload(
        replies: List<Pair<Int, String>>,
        events: List<Pair<String, String>>,
    ): String = buildJsonObject {
        put("replies", buildJsonArray {
            replies.forEach { (seq, wire) ->
                add(buildJsonArray { add(JsonPrimitive(seq)); add(JsonPrimitive(wire)) })
            }
        })
        put("events", buildJsonArray {
            events.forEach { (name, args) ->
                add(buildJsonArray { add(JsonPrimitive(name)); add(JsonPrimitive(args)) })
            }
        })
    }.toString()

    /**
     * Decodes a JavaScript string result. Chrome's callback delivers the JSON encoding of the
     * script value, so `'OK'` arrives as `"OK"`. Non-string values are returned as their JSON
     * text; null stays null.
     */
    fun stringResult(raw: String?): String? {
        if (raw == null || raw.length > 4_096) return raw?.take(4_096)
        return try {
            val element = Json.parseToJsonElement(raw)
            if (element is JsonPrimitive && element.isString) element.content else raw
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Decodes a drain result; malformed rows are dropped instead of failing the pump. */
    fun decodeRequests(raw: String?, maxItems: Int): List<Pair<Int, String>> {
        if (raw == null || raw.length > 256 * 1024) return emptyList()
        val array = try {
            Json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonArray
        } catch (_: IllegalArgumentException) {
            null
        } ?: return emptyList()
        val result = ArrayList<Pair<Int, String>>(minOf(array.size, maxItems))
        for (element in array.take(maxItems)) {
            val row = element as? kotlinx.serialization.json.JsonArray ?: continue
            if (row.size != 2) continue
            // The channel pushes seq as a JS number; accept its JSON text or a quoted form.
            val seq = (row[0] as? JsonPrimitive)?.content?.toIntOrNull() ?: continue
            val wire = (row[1] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            if (seq < 0 || wire.length > 65_536) continue
            result += seq to wire
        }
        return result
    }
}
