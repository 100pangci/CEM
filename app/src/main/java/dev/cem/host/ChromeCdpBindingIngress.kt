package dev.cem.host

import dev.cem.bridge.cdp.CdpEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** One-shot receipt of a constant message from the isolated world of a disposable lab target. */
internal class ChromeCdpBindingIngress(
    private val session: String,
    private val frame: String,
    private val world: String,
    private val binding: String,
    private val challenge: String,
) {
    data class Context(val id: Int, val uniqueId: String)

    private var current: Context? = null
    private var invalid = false
    private var accepted = false
    private val contextReady = CompletableDeferred<Context?>()
    private val replyReady = CompletableDeferred<String?>()

    @Synchronized
    fun onEvent(event: CdpEvent) {
        if (invalid || event.sessionId != session) return
        val params = event.params
        when (event.method) {
            "Runtime.executionContextCreated" -> {
                val context = params?.get("context") as? JsonObject ?: return
                val aux = context["auxData"] as? JsonObject ?: return
                if (context["name"] != JsonPrimitive(world) || aux["frameId"] != JsonPrimitive(frame) ||
                    aux["isDefault"] != JsonPrimitive(false) || aux["type"] != JsonPrimitive("isolated")
                ) return
                val id = context.positiveInt("id") ?: return
                val unique = (context["uniqueId"] as? JsonPrimitive)
                    ?.takeIf { it.isString && it.content.length in 1..128 }?.content ?: return
                if (current != null) {
                    invalidate()
                    return
                }
                val confirmed = Context(id, unique)
                current = confirmed
                contextReady.complete(confirmed)
            }
            "Runtime.bindingCalled" -> {
                val context = current ?: return
                if (!accepted && params != null && params.positiveInt("executionContextId") == context.id &&
                    params["name"] == JsonPrimitive(binding) && params["payload"] == JsonPrimitive(challenge)
                ) {
                    accepted = true
                    replyReady.complete((params["payload"] as JsonPrimitive).content)
                }
            }
            "Runtime.executionContextsCleared" -> invalidate()
            "Runtime.executionContextDestroyed" -> current?.let {
                if (params?.positiveInt("executionContextId") == it.id ||
                    params?.get("executionContextUniqueId") == JsonPrimitive(it.uniqueId)
                ) invalidate()
            }
            "Page.frameNavigated" -> {
                val navigated = params?.get("frame") as? JsonObject
                if (navigated?.get("id") == JsonPrimitive(frame)) invalidate()
            }
            "Page.frameDetached" -> if (params?.get("frameId") == JsonPrimitive(frame)) invalidate()
        }
    }

    suspend fun awaitContext(): Context? {
        val observed = withTimeoutOrNull(1_500) { contextReady.await() } ?: return null
        return synchronized(this) { current?.takeIf { it == observed } }
    }
    suspend fun awaitMessage(): String? = withTimeoutOrNull(1_500) { replyReady.await() }?.takeIf { hasReceipt() }

    @Synchronized
    fun hasReceipt(): Boolean = !invalid && accepted

    private fun invalidate() {
        invalid = true
        current = null
        contextReady.complete(null)
        replyReady.complete(null)
    }

    private fun JsonObject.positiveInt(key: String): Int? = (get(key) as? JsonPrimitive)
        ?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }
}
