package dev.cem.host.execution

import dev.cem.bridge.cdp.FakeCdpTransport
import dev.cem.bridge.cdp.errorResponse
import dev.cem.bridge.cdp.event
import dev.cem.bridge.cdp.longValue
import dev.cem.bridge.cdp.response
import dev.cem.bridge.cdp.stringValue
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals

/** In-process fake browser for the fixed CDP command subset used by the execution backend. */
internal class FakeChrome(
    private val transport: FakeCdpTransport,
    val product: String = "Chrome/Test",
) {
    private val lock = Any()
    private val requests = ArrayList<JsonObject>()
    private val unexpectedMethods = ArrayList<String>()
    private val targetSessions = LinkedHashMap<String, String>()
    private var nextContext = 1
    private var nextTarget = 1
    private var nextSession = 1
    private var nextScript = 1
    private var mainFrameIdValue = "frame-1"
    private var loaderIdValue = "loader-1"
    private var urlValue = "about:blank"
    private var currentSessionValue: String? = null
    private var lastContextValue: String? = null

    var evaluateReturnsException = false

    init {
        transport.onSend = ::handle
    }

    val mainFrameId: String get() = synchronized(lock) { mainFrameIdValue }
    val currentSession: String
        get() = synchronized(lock) { checkNotNull(currentSessionValue) { "no attached session" } }
    val lastBrowserContextId: String?
        get() = synchronized(lock) { lastContextValue }
    val methods: List<String>
        get() = synchronized(lock) { requests.mapNotNull { it.stringValue("method") } }
    val unexpected: List<String>
        get() = synchronized(lock) { unexpectedMethods.toList() }

    fun requestsFor(method: String): List<JsonObject> =
        synchronized(lock) { requests.filter { it.stringValue("method") == method } }

    fun sessionFor(targetId: String): String? = synchronized(lock) { targetSessions[targetId] }

    fun emitFrameNavigated(
        loaderId: String,
        url: String = "https://example.test/",
        frameId: String = mainFrameId,
        session: String = currentSession,
    ) {
        synchronized(lock) {
            loaderIdValue = loaderId
            urlValue = url
            mainFrameIdValue = frameId
        }
        emitSession(
            "Page.frameNavigated",
            buildJsonObject {
                put(
                    "frame",
                    buildJsonObject {
                        put("id", frameId)
                        put("loaderId", loaderId)
                        put("url", url)
                    },
                )
            },
            session,
        )
    }

    fun emitContextCreated(
        name: String,
        id: Int,
        uniqueId: String,
        frameId: String = mainFrameId,
        isDefault: Boolean = false,
        type: String = "isolated",
        session: String = currentSession,
    ) {
        emitSession(
            "Runtime.executionContextCreated",
            buildJsonObject {
                put(
                    "context",
                    buildJsonObject {
                        put("name", name)
                        put("id", id)
                        put("uniqueId", uniqueId)
                        put(
                            "auxData",
                            buildJsonObject {
                                put("frameId", frameId)
                                put("isDefault", isDefault)
                                put("type", type)
                            },
                        )
                    },
                )
            },
            session,
        )
    }

    fun emitContextDestroyed(
        id: Int? = null,
        uniqueId: String? = null,
        session: String = currentSession,
    ) {
        emitSession(
            "Runtime.executionContextDestroyed",
            buildJsonObject {
                if (id != null) put("executionContextId", id)
                if (uniqueId != null) put("executionContextUniqueId", uniqueId)
            },
            session,
        )
    }

    fun emitContextsCleared(session: String = currentSession) {
        emitSession("Runtime.executionContextsCleared", JsonObject(emptyMap()), session)
    }

    fun emitBindingCalled(
        contextId: Int,
        name: String,
        payload: String,
        session: String = currentSession,
    ) {
        emitSession(
            "Runtime.bindingCalled",
            buildJsonObject {
                put("executionContextId", contextId)
                put("name", name)
                put("payload", payload)
            },
            session,
        )
    }

    fun emitSession(method: String, params: JsonObject, session: String = currentSession) {
        transport.emit(event(method, params, session))
    }

    fun emitBrowser(method: String, params: JsonObject) {
        transport.emit(event(method, params, null))
    }

    private fun handle(request: JsonObject) {
        synchronized(lock) { requests += request }
        val id = request.longValue("id") ?: return
        val method = request.stringValue("method") ?: return
        val requestSession = request.stringValue("sessionId")
        val params = request["params"] as? JsonObject ?: JsonObject(emptyMap())
        val result = when (method) {
            "Browser.getVersion" -> buildJsonObject {
                put("product", product)
                put("protocolVersion", "1.3")
            }
            "Target.createBrowserContext" -> {
                val context = synchronized(lock) {
                    "browser-context-${nextContext++}".also { lastContextValue = it }
                }
                buildJsonObject { put("browserContextId", context) }
            }
            "Target.createTarget" -> {
                val target = synchronized(lock) { "target-${nextTarget++}" }
                buildJsonObject { put("targetId", target) }
            }
            "Target.attachToTarget" -> {
                val targetId = params.stringValue("targetId").orEmpty()
                val session = synchronized(lock) {
                    "session-${nextSession++}".also {
                        currentSessionValue = it
                        targetSessions[targetId] = it
                    }
                }
                buildJsonObject { put("sessionId", session) }
            }
            "Page.enable", "Runtime.enable", "Runtime.addBinding", "Runtime.removeBinding",
            "Page.reload", "Target.disposeBrowserContext", "Page.removeScriptToEvaluateOnNewDocument",
            -> JsonObject(emptyMap())
            "Page.getFrameTree" -> synchronized(lock) {
                buildJsonObject {
                    put(
                        "frameTree",
                        buildJsonObject {
                            put(
                                "frame",
                                buildJsonObject {
                                    put("id", mainFrameIdValue)
                                    put("loaderId", loaderIdValue)
                                    put("url", urlValue)
                                },
                            )
                        },
                    )
                }
            }
            "Page.navigate" -> buildJsonObject {
                put("frameId", mainFrameId)
                put("loaderId", synchronized(lock) { loaderIdValue })
            }
            "Page.addScriptToEvaluateOnNewDocument" -> {
                val identifier = synchronized(lock) { "script-${nextScript++}" }
                buildJsonObject { put("identifier", identifier) }
            }
            "Runtime.evaluate" -> if (evaluateReturnsException) {
                buildJsonObject {
                    put("exceptionDetails", buildJsonObject { put("text", "delivery failed") })
                }
            } else {
                buildJsonObject {
                    put(
                        "result",
                        buildJsonObject {
                            put("type", "boolean")
                            put("value", true)
                        },
                    )
                }
            }
            else -> {
                synchronized(lock) { unexpectedMethods += method }
                errorResponse(id, -32601, "unexpected method", sessionId = requestSession)
                return
            }
        }
        transport.emit(response(id, result, requestSession))
    }
}

internal class ExecutionFixture(
    val transport: FakeCdpTransport,
    val chrome: FakeChrome,
    val backend: CdpExecutionBackend,
    val listener: RecordingListener,
) : AutoCloseable {
    override fun close() = backend.close()
}

internal class OpenedTarget(
    val target: CdpTargetAuthority,
    val document: CdpDocumentAuthority,
)

internal suspend fun newExecutionFixture(
    config: CdpExecutionBackend.Config = CdpExecutionBackend.Config(),
): ExecutionFixture {
    val transport = FakeCdpTransport()
    val chrome = FakeChrome(transport)
    val backend = CdpExecutionBackend.connect(
        transport,
        CdpExecutionGrant.hostCreatedDisposableTargets(chrome.product),
        config,
    )
    val listener = RecordingListener()
    backend.addListener(listener)
    return ExecutionFixture(transport, chrome, backend, listener)
}

internal suspend fun ExecutionFixture.createTargetWithDocument(): OpenedTarget {
    val target = backend.createTarget()
    val opened = listener.await { it is CdpExecutionEvent.DocumentOpened }
        as CdpExecutionEvent.DocumentOpened
    return OpenedTarget(target, opened.document)
}

internal class RecordingListener : CdpExecutionBackend.Listener {
    private val lock = Any()
    private val recorded = ArrayList<CdpExecutionEvent>()

    override fun onEvent(event: CdpExecutionEvent) {
        synchronized(lock) { recorded += event }
    }

    fun events(): List<CdpExecutionEvent> = synchronized(lock) { recorded.toList() }

    fun clear() = synchronized(lock) { recorded.clear() }

    suspend fun await(
        timeoutMillis: Long = 3_000L,
        predicate: (CdpExecutionEvent) -> Boolean,
    ): CdpExecutionEvent {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (true) {
            events().firstOrNull(predicate)?.let { return it }
            if (System.nanoTime() >= deadline) {
                val seen = events().joinToString { it.javaClass.simpleName }
                throw AssertionError("Timed out waiting for a matching lifecycle event; saw [$seen]")
            }
            delay(1)
        }
    }
}

internal fun JsonObject.parameters(): JsonObject =
    this["params"] as? JsonObject ?: JsonObject(emptyMap())

internal suspend fun expectExecutionFailure(
    code: CdpExecutionCode,
    block: suspend () -> Unit,
) {
    try {
        block()
        throw AssertionError("Expected CdpExecutionFailure($code)")
    } catch (failure: CdpExecutionFailure) {
        assertEquals("failure code", code, failure.code)
    }
}
