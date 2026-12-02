package dev.cem.host

import dev.cem.bridge.cdp.CdpClient
import dev.cem.bridge.cdp.CdpSession
import dev.cem.bridge.cdp.ChromeLocalCdpTransport
import dev.cem.host.execution.CdpCloseReason
import dev.cem.host.execution.CdpExecutionBackend
import dev.cem.host.execution.CdpExecutionCode
import dev.cem.host.execution.CdpExecutionEvent
import dev.cem.host.execution.CdpExecutionFailure
import dev.cem.host.execution.CdpExecutionGrant
import dev.cem.host.execution.CdpExecutionHost
import dev.cem.runtime.api.JavaScriptApiSurface
import dev.cem.bridge.rpc.DocumentKey as RpcDocumentKey
import dev.cem.bridge.rpc.FrameKey as RpcFrameKey
import dev.cem.bridge.rpc.LeaseBinding
import dev.cem.bridge.rpc.RpcFixture
import dev.cem.bridge.rpc.ProfileKey as RpcProfileKey
import dev.cem.bridge.rpc.TransportSessionId
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Debug-only experiment. It neither enables DevTools nor names targets that it did not create. */
internal object ChromeCdpLab {
    enum class Result { CONNECTION_FAILED, VERSION_MISMATCH, FIXTURE_FAILED, CLEANUP_FAILED, PASSED }

    private const val EXPECTED_CHROME_PRODUCT = "Chrome/158.0.8127.42"
    private const val LAB_EVENT_TIMEOUT_MILLIS = 5_000L
    private const val MAX_LAB_SCRIPT_CHARS = 256 * 1024
    private const val LAB_VERSION = "1.0.0"
    private const val LAB_EXTENSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private const val LAB_MANIFEST_TEXT =
        "{\"manifest_version\":3,\"name\":\"CEM CDP execution lab\",\"version\":\"$LAB_VERSION\"}"
    private const val LAB_API_PROBE_PAYLOAD = "{\"probe\":\"api-surface\"}"
    private val LAB_API_METHODS = listOf("tabs.query", "runtime.getVersion")

    suspend fun run(): Result = withTimeoutOrNull(20_000) {
        val transport = try {
            ChromeLocalCdpTransport.connect()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withTimeoutOrNull Result.CONNECTION_FAILED
        }
        try {
            CdpClient(transport, CdpClient.Config(defaultTimeoutMillis = 3_000)).use { client ->
                if (client.send("Browser.getVersion").string("product") != EXPECTED_CHROME_PRODUCT) {
                    return@use Result.VERSION_MISMATCH
                }
                testDisposableContext(client)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.FIXTURE_FAILED
        } finally {
            transport.close()
        }
    } ?: Result.FIXTURE_FAILED

    suspend fun runExecutionBackend(): Result {
        var backend: CdpExecutionBackend? = null
        var result = Result.FIXTURE_FAILED
        try {
            result = withTimeoutOrNull(20_000) {
                val contentApi = loadCurrentContentApi()
                    ?: return@withTimeoutOrNull Result.FIXTURE_FAILED
                val connected = try {
                    CdpExecutionHost.connect(
                        CdpExecutionGrant.hostCreatedDisposableTargets(EXPECTED_CHROME_PRODUCT),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: CdpExecutionFailure) {
                    return@withTimeoutOrNull if (failure.code == CdpExecutionCode.BUILD_MISMATCH) {
                        Result.VERSION_MISMATCH
                    } else {
                        Result.CONNECTION_FAILED
                    }
                } catch (_: Exception) {
                    return@withTimeoutOrNull Result.CONNECTION_FAILED
                }
                backend = connected
                runExecutionBackendProbe(connected, contentApi)
            } ?: Result.FIXTURE_FAILED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            result = Result.FIXTURE_FAILED
        } finally {
            backend?.let { connected ->
                val cleaned = withContext(NonCancellable) {
                    runCatching { connected.shutdown() }.isSuccess
                }
                if (!cleaned) result = Result.CLEANUP_FAILED
            }
        }
        return result
    }

    private suspend fun runExecutionBackendProbe(
        backend: CdpExecutionBackend,
        contentApi: String,
    ): Result {
        val documentsOpened = Channel<CdpExecutionEvent.DocumentOpened>(Channel.UNLIMITED)
        val documentsClosed = Channel<CdpExecutionEvent.DocumentClosed>(Channel.UNLIMITED)
        val worldsOpened = Channel<CdpExecutionEvent.WorldOpened>(Channel.UNLIMITED)
        val messages = Channel<CdpExecutionEvent.BindingMessage>(Channel.UNLIMITED)
        val subscription = backend.addListener { event ->
            when (event) {
                is CdpExecutionEvent.DocumentOpened -> documentsOpened.trySend(event)
                is CdpExecutionEvent.DocumentClosed -> documentsClosed.trySend(event)
                is CdpExecutionEvent.WorldOpened -> worldsOpened.trySend(event)
                is CdpExecutionEvent.BindingMessage -> messages.trySend(event)
                else -> Unit
            }
        }
        try {
            val target = backend.createTarget()
            val firstDocument = withTimeoutOrNull(LAB_EVENT_TIMEOUT_MILLIS) {
                documentsOpened.receive()
            } ?: return Result.FIXTURE_FAILED
            if (firstDocument.document.observedUrl != "about:blank") return Result.FIXTURE_FAILED

            val registration = backend.registerWorld(target)
            val apiSurface = JavaScriptApiSurface.describe(LAB_API_METHODS)
            val metadata = buildJsonObject {
                put("manifestText", LAB_MANIFEST_TEXT)
                put("id", LAB_EXTENSION_ID)
                put("apiSurface", apiSurface)
            }
            backend.addDocumentStartScript(
                registration,
                executionProbeScript(contentApi, metadata, registration.receiverName, registration.bindingName),
            )
            backend.reload(target)

            val closedDocument = withTimeoutOrNull(LAB_EVENT_TIMEOUT_MILLIS) {
                var found: CdpExecutionEvent.DocumentClosed? = null
                while (found == null) {
                    val event = documentsClosed.receive()
                    if (event.document === firstDocument.document) found = event
                }
                found
            } ?: return Result.FIXTURE_FAILED
            if (closedDocument.reason != CdpCloseReason.NAVIGATION) return Result.FIXTURE_FAILED

            val nextDocument = withTimeoutOrNull(LAB_EVENT_TIMEOUT_MILLIS) {
                documentsOpened.receive()
            } ?: return Result.FIXTURE_FAILED
            if (nextDocument.document === firstDocument.document ||
                nextDocument.document.observedUrl != "about:blank"
            ) return Result.FIXTURE_FAILED

            val world = withTimeoutOrNull(LAB_EVENT_TIMEOUT_MILLIS) {
                var found: CdpExecutionEvent.WorldOpened? = null
                while (found == null) {
                    val event = worldsOpened.receive()
                    if (event.world.document === nextDocument.document) found = event
                }
                found
            } ?: return Result.FIXTURE_FAILED

            var delivered = false
            repeat(20) {
                if (!delivered) {
                    delivered = backend.deliver(world.world, LAB_API_PROBE_PAYLOAD)
                    if (!delivered) delay(50)
                }
            }
            if (!delivered) return Result.FIXTURE_FAILED

            val reply = withTimeoutOrNull(LAB_EVENT_TIMEOUT_MILLIS) {
                var found: CdpExecutionEvent.BindingMessage? = null
                while (found == null) {
                    val event = messages.receive()
                    if (event.world === world.world) found = event
                }
                found
            } ?: return Result.FIXTURE_FAILED
            val result = try {
                Json.parseToJsonElement(reply.payload) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            } ?: return Result.FIXTURE_FAILED
            return if (
                result["probe"] == JsonPrimitive("api-surface") &&
                result["tabsQuery"] == JsonPrimitive("function") &&
                result["runtimeVersion"] == JsonPrimitive(LAB_VERSION)
            ) {
                Result.PASSED
            } else {
                Result.FIXTURE_FAILED
            }
        } finally {
            subscription.close()
            documentsOpened.close()
            documentsClosed.close()
            worldsOpened.close()
            messages.close()
        }
    }

    private fun executionProbeScript(
        contentApi: String,
        metadata: JsonObject,
        receiverName: String,
        bindingName: String,
    ): String = """
        (() => {
          const install = ($contentApi);
          const metadata = $metadata;
          install(metadata, async () => { throw new Error('unexpected API request in metadata probe'); });
          const receiver = ${JsonPrimitive(receiverName)};
          const binding = ${JsonPrimitive(bindingName)};
          globalThis[receiver] = payload => {
            if (payload?.probe !== 'api-surface') return;
            globalThis[binding](JSON.stringify({
              probe: payload.probe,
              tabsQuery: typeof globalThis.chrome?.tabs?.query,
              runtimeVersion: globalThis.chrome.runtime.getVersion()
            }));
          };
        })();
    """.trimIndent()

    private fun loadCurrentContentApi(): String? = try {
        ChromeCdpLab::class.java.getResourceAsStream("/dev/cem/runtime/content-api.js")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?.takeIf { it.isNotBlank() && it.length <= MAX_LAB_SCRIPT_CHARS }
    } catch (_: Exception) {
        null
    }

    private suspend fun testDisposableContext(client: CdpClient): Result {
        val context = client.send("Target.createBrowserContext", buildJsonObject { put("disposeOnDetach", true) })
            .string("browserContextId")
        val cleaned: Boolean
        val success = try {
            val target = client.send("Target.createTarget", buildJsonObject {
                put("browserContextId", context)
                put("url", "about:blank")
                put("background", true)
            }).string("targetId")
            val session = client.send("Target.attachToTarget", buildJsonObject {
                put("targetId", target)
                put("flatten", true)
            }).string("sessionId")
            client.session(session).use { page ->
                page.send("Page.enable")
                for ((world, script) in worlds) {
                    page.send("Page.addScriptToEvaluateOnNewDocument", buildJsonObject {
                        put("worldName", world)
                        put("source", script)
                    })
                }
                val first = checkPage(page, "Page.navigate", buildJsonObject { put("url", fixtureUrl) })
                // A successful reload must have a different, browser-reported loader ID.
                val reloaded = first?.let { checkPage(page, "Page.reload", buildJsonObject { put("loaderId", it) }) }
                first != null && reloaded != null && first != reloaded && checkIsolatedBinding(page, context, reloaded)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        } finally {
            // If the socket disappears, Chromium's disposeOnDetach provides a second cleanup path.
            cleaned = withContext(NonCancellable) {
                runCatching {
                    client.send("Target.disposeBrowserContext", buildJsonObject { put("browserContextId", context) },
                        timeoutMillis = 2_000)
                }.isSuccess
            }
        }
        return when {
            !cleaned -> Result.CLEANUP_FAILED
            success -> Result.PASSED
            else -> Result.FIXTURE_FAILED
        }
    }

    private suspend fun checkPage(page: CdpSession, method: String, params: JsonObject): String? {
        val loaded = CompletableDeferred<Unit>()
        page.addEventListener { event ->
            if (event.method == "Page.loadEventFired") loaded.complete(Unit)
        }.use {
            val navigation = page.send(method, params)
            if (navigation.containsKey("errorText")) return null
            if (withTimeoutOrNull(3_000) { loaded.await() } == null) return null
        }
        val frame = topFrame(page) ?: return null
        if (frame["url"] != JsonPrimitive(fixtureUrl)) return null
        val checked = page.send("Runtime.evaluate", buildJsonObject {
            put("expression", "window.cemLabPassed === true")
            put("returnByValue", true)
        })
        return if (checked.isTrueEvaluation()) frame.string("loaderId") else null
    }

    /** The binding probe runs after load; it adds no new claim about injection timing. */
    private suspend fun checkIsolatedBinding(page: CdpSession, browserContext: String, loaderId: String): Boolean {
        val frame = topFrame(page) ?: return false
        if (frame["url"] != JsonPrimitive(fixtureUrl) || frame["loaderId"] != JsonPrimitive(loaderId)) return false
        val frameId = frame.string("id")
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val world = "cem_receipt_$suffix"
        val binding = "__cemReceipt_$suffix"
        val receiver = "__cemReply_$suffix"
        val challenge = UUID.randomUUID().toString()
        val request = buildJsonObject {
            put("id", suffix)
            put("method", RpcFixture.ECHO_METHOD)
            put("params", buildJsonObject { put("value", challenge) })
        }
        val gate = ChromeCdpBindingIngress(page.id, frameId, world, binding, request.toString())
        return page.addEventListener(gate::onEvent).use {
            page.send("Runtime.enable")
            val isolated = page.send("Page.createIsolatedWorld", buildJsonObject {
                put("frameId", frameId)
                put("worldName", world)
            })
            val context = gate.awaitContext() ?: return false
            if (isolated["executionContextId"] != JsonPrimitive(context.id)) return false
            page.send("Runtime.addBinding", buildJsonObject {
                put("name", binding)
                put("executionContextName", world)
            })
            val main = page.send("Runtime.evaluate", buildJsonObject {
                put("expression", "typeof globalThis.$binding === 'undefined'")
                put("returnByValue", true)
            })
            if (!main.isTrueEvaluation()) return false
            val invoked = page.send("Runtime.evaluate", buildJsonObject {
                put("uniqueContextId", context.uniqueId)
                put("expression", "globalThis.$receiver = msg => msg.id === '$suffix' && msg.value === '$challenge'; " +
                    "globalThis.$binding(${JsonPrimitive(request.toString())}); true")
                put("returnByValue", true)
            })
            if (!invoked.isTrueEvaluation()) return false
            val verified = gate.awaitMessage() ?: return false
            val reply = runAuthorizedLabEcho(
                LeaseBinding(TransportSessionId(page.id), RpcFrameKey(frameId), RpcDocumentKey(loaderId),
                    RpcProfileKey(browserContext, incognito = true), labEchoInstallation(suffix)),
                verified,
            ) ?: return false
            val wire = buildJsonObject { put("id", reply.requestId); put("value", reply.value) }
            if (!gate.hasReceipt()) return false
            val delivered = page.send("Runtime.evaluate", buildJsonObject {
                put("uniqueContextId", context.uniqueId)
                put("expression", "globalThis.$receiver($wire)")
                put("returnByValue", true)
            })
            if (!delivered.isTrueEvaluation()) return false
            val hidden = page.send("Runtime.evaluate", buildJsonObject {
                put("expression", "typeof globalThis.$receiver === 'undefined'")
                put("returnByValue", true)
            })
            if (!hidden.isTrueEvaluation()) return false
            val after = topFrame(page) ?: return false
            after["id"] == JsonPrimitive(frameId) && after["loaderId"] == JsonPrimitive(loaderId) &&
                after["url"] == JsonPrimitive(fixtureUrl) && !page.isDetached && gate.hasReceipt()
        }
    }

    private suspend fun topFrame(page: CdpSession): JsonObject? =
        (page.send("Page.getFrameTree")["frameTree"] as? JsonObject)?.get("frame") as? JsonObject

    private fun JsonObject.isTrueEvaluation(): Boolean = !containsKey("exceptionDetails") &&
        (get("result") as? JsonObject)?.get("value") == JsonPrimitive(true)

    private fun JsonObject.string(field: String): String = (this[field] as? JsonPrimitive)
        ?.takeIf { it.isString && it.content.length in 1..128 }?.content
        ?: error("missing or invalid CDP result")

    private val worlds = listOf(
        "cem_fixture_a" to """
            if (typeof globalThis.cemWorldB === 'undefined') {
              globalThis.cemWorldA = true;
              document.addEventListener('cem-fixture', () => document.documentElement.dataset.cemA = 'ready', {once:true});
            }
        """.trimIndent(),
        "cem_fixture_b" to """
            if (typeof globalThis.cemWorldA === 'undefined') {
              globalThis.cemWorldB = true;
              document.addEventListener('cem-fixture', () => document.documentElement.dataset.cemB = 'ready', {once:true});
            }
        """.trimIndent(),
    )
    private val fixtureUrl = "data:text/html;base64," + Base64.getEncoder().encodeToString(
        """<!doctype html><meta charset="utf-8"><script>
           document.dispatchEvent(new Event('cem-fixture'));
           window.cemLabPassed = document.documentElement.dataset.cemA === 'ready' &&
               document.documentElement.dataset.cemB === 'ready' &&
               typeof globalThis.cemWorldA === 'undefined' && typeof globalThis.cemWorldB === 'undefined';
           </script><title>CEM isolation fixture</title>""".trimIndent().toByteArray(Charsets.UTF_8),
    )
}
