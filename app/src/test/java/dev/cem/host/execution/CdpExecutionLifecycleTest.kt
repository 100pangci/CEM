package dev.cem.host.execution

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CdpExecutionLifecycleTest {
    @Test
    fun documentAndWorldAuthoritiesAdvanceOnlyOnBrowserAttestedEvents() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            val first = fixture.createTargetWithDocument()
            val registration = fixture.backend.registerWorld(first.target)

            assertTrue(registration.worldName.matches(Regex("cem_world_[0-9a-f]{16}")))
            assertTrue(registration.bindingName.matches(Regex("__cemBinding_[0-9a-f]{16}")))
            assertTrue(registration.receiverName.matches(Regex("__cemReceiver_[0-9a-f]{16}")))
            val binding = fixture.chrome.requestsFor("Runtime.addBinding").single()
            assertEquals(
                registration.bindingName,
                binding.parameters()["name"]?.jsonPrimitive?.content,
            )
            assertEquals(
                registration.worldName,
                binding.parameters()["executionContextName"]?.jsonPrimitive?.content,
            )

            fixture.backend.addDocumentStartScript(registration, "globalThis.cem = 1;")
            val script = fixture.chrome.requestsFor("Page.addScriptToEvaluateOnNewDocument").single()
            assertEquals(
                registration.worldName,
                script.parameters()["worldName"]?.jsonPrimitive?.content,
            )
            assertEquals(
                "globalThis.cem = 1;",
                script.parameters()["source"]?.jsonPrimitive?.content,
            )

            val second = navigate(fixture, first.document, "loader-2", "https://example.test/page")
            val firstClosed = fixture.listener.await {
                it is CdpExecutionEvent.DocumentClosed && it.document === first.document
            } as CdpExecutionEvent.DocumentClosed
            assertEquals(CdpCloseReason.NAVIGATION, firstClosed.reason)
            assertEquals("https://example.test/page", second.observedUrl)

            fixture.chrome.emitContextCreated(registration.worldName, 19, "unique-19")
            val worldOpened = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened
            } as CdpExecutionEvent.WorldOpened
            assertSame(second, worldOpened.world.document)
            assertSame(registration, worldOpened.world.registration)

            fixture.chrome.emitBindingCalled(19, registration.bindingName, """{"id":"1"}""")
            val message = fixture.listener.await {
                it is CdpExecutionEvent.BindingMessage
            } as CdpExecutionEvent.BindingMessage
            assertSame(worldOpened.world, message.world)
            assertEquals("""{"id":"1"}""", message.payload)

            val messagesBefore = fixture.listener.events().count {
                it is CdpExecutionEvent.BindingMessage
            }
            fixture.chrome.emitBindingCalled(20, registration.bindingName, """{"id":"2"}""")
            fixture.chrome.emitBindingCalled(19, "__cemBinding_other", """{"id":"3"}""")
            delay(100)
            assertEquals(
                messagesBefore,
                fixture.listener.events().count { it is CdpExecutionEvent.BindingMessage },
            )

            assertTrue(
                fixture.backend.deliver(
                    worldOpened.world,
                    """{"id":"1","value":"ok"}""",
                ),
            )
            val evaluate = fixture.chrome.requestsFor("Runtime.evaluate").last()
            assertEquals(
                "unique-19",
                evaluate.parameters()["uniqueContextId"]?.jsonPrimitive?.content,
            )
            assertFalse(evaluate.parameters().containsKey("contextId"))
            assertEquals(
                "true",
                evaluate.parameters()["returnByValue"]?.jsonPrimitive?.content,
            )
            val expression = evaluate.parameters()["expression"]!!.jsonPrimitive.content
            assertTrue(
                expression.startsWith("globalThis[\"${registration.receiverName}\"]("),
            )

            fixture.chrome.emitFrameNavigated("loader-3", "https://example.test/next")
            fixture.listener.await {
                it is CdpExecutionEvent.DocumentClosed &&
                    it.document === second &&
                    it.reason == CdpCloseReason.NAVIGATION
            }
            fixture.listener.await {
                it is CdpExecutionEvent.WorldClosed &&
                    it.world === worldOpened.world &&
                    it.reason == CdpCloseReason.NAVIGATION
            }
            fixture.chrome.emitBindingCalled(19, registration.bindingName, """{"id":"4"}""")
            delay(100)
            assertEquals(
                messagesBefore,
                fixture.listener.events().count { it is CdpExecutionEvent.BindingMessage },
            )
            expectExecutionFailure(CdpExecutionCode.WORLD_UNAVAILABLE) {
                fixture.backend.deliver(worldOpened.world, "{}")
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun contextsMustBeTheMainFrameIsolatedWorldAndDuplicatesReplace() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            val opened = fixture.createTargetWithDocument()
            val registration = fixture.backend.registerWorld(opened.target)
            navigate(fixture, opened.document, "loader-2", "https://example.test/")

            fixture.chrome.emitContextCreated(registration.worldName, 11, "u11", isDefault = true)
            fixture.chrome.emitContextCreated(registration.worldName, 12, "u12", frameId = "child-frame")
            fixture.chrome.emitContextCreated(registration.worldName, 13, "u13", type = "default")
            fixture.chrome.emitContextCreated("cem_world_other", 14, "u14")
            delay(100)
            assertTrue(
                fixture.listener.events().none { it is CdpExecutionEvent.WorldOpened },
            )

            fixture.chrome.emitContextCreated(registration.worldName, 15, "u15")
            val first = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened
            } as CdpExecutionEvent.WorldOpened
            fixture.chrome.emitContextCreated(registration.worldName, 16, "u16")
            val replacement = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened && it.world !== first.world
            } as CdpExecutionEvent.WorldOpened
            fixture.listener.await {
                it is CdpExecutionEvent.WorldClosed &&
                    it.world === first.world &&
                    it.reason == CdpCloseReason.CONTEXT_REPLACED
            }

            fixture.chrome.emitContextDestroyed(16, "u16")
            fixture.listener.await {
                it is CdpExecutionEvent.WorldClosed &&
                    it.world === replacement.world &&
                    it.reason == CdpCloseReason.CONTEXT_DESTROYED
            }

            fixture.chrome.emitContextCreated(registration.worldName, 17, "u17")
            val third = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened && it.world !== first.world &&
                    it.world !== replacement.world
            } as CdpExecutionEvent.WorldOpened
            fixture.chrome.emitContextsCleared()
            fixture.listener.await {
                it is CdpExecutionEvent.WorldClosed &&
                    it.world === third.world &&
                    it.reason == CdpCloseReason.CONTEXT_CLEARED
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun frameDetachAndRendererCrashRevokeAuthoritiesButKeepTheRegistration() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            val opened = fixture.createTargetWithDocument()
            val registration = fixture.backend.registerWorld(opened.target)
            val second = navigate(fixture, opened.document, "loader-2", "https://example.test/")
            fixture.chrome.emitContextCreated(registration.worldName, 19, "unique-19")
            val world = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened
            } as CdpExecutionEvent.WorldOpened

            fixture.chrome.emitSession(
                "Page.frameDetached",
                buildJsonObject { put("frameId", fixture.chrome.mainFrameId) },
            )
            fixture.listener.await {
                it is CdpExecutionEvent.WorldClosed &&
                    it.world === world.world &&
                    it.reason == CdpCloseReason.FRAME_DETACHED
            }
            fixture.listener.await {
                it is CdpExecutionEvent.DocumentClosed &&
                    it.document === second &&
                    it.reason == CdpCloseReason.FRAME_DETACHED
            }

            val third = navigate(fixture, second, "loader-3", "https://example.test/third")
            fixture.chrome.emitContextCreated(registration.worldName, 23, "unique-23")
            val thirdWorld = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened && it.world.document === third
            } as CdpExecutionEvent.WorldOpened
            fixture.chrome.emitSession("Inspector.targetCrashed", JsonObject(emptyMap()))
            fixture.listener.await {
                it is CdpExecutionEvent.WorldClosed &&
                    it.world === thirdWorld.world &&
                    it.reason == CdpCloseReason.RENDERER_CRASHED
            }
            fixture.listener.await {
                it is CdpExecutionEvent.DocumentClosed &&
                    it.document === third &&
                    it.reason == CdpCloseReason.RENDERER_CRASHED
            }
            fixture.listener.await {
                it is CdpExecutionEvent.TargetClosed &&
                    it.reason == CdpCloseReason.RENDERER_CRASHED
            }
            expectExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN) {
                fixture.backend.registerWorld(opened.target)
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun browserLevelTargetCrashRetiresOnlyTheCrashedTarget() = runBlocking<Unit> {
        val fixture = newExecutionFixture(CdpExecutionBackend.Config(maxTargets = 2))
        try {
            val first = fixture.backend.createTarget()
            val firstDocument = fixture.listener.await {
                it is CdpExecutionEvent.DocumentOpened && it.document.target === first
            } as CdpExecutionEvent.DocumentOpened
            val second = fixture.backend.createTarget()
            fixture.listener.await {
                it is CdpExecutionEvent.DocumentOpened && it.document.target === second
            }

            val registration = fixture.backend.registerWorld(first)
            val firstTargetId = fixture.chrome.requestsFor("Target.attachToTarget")
                .first().parameters()["targetId"]!!.jsonPrimitive.content
            val firstSession = fixture.chrome.sessionFor(firstTargetId)
                ?: throw AssertionError("missing session for $firstTargetId")
            fixture.chrome.emitContextCreated(
                registration.worldName,
                31,
                "u31",
                session = firstSession,
            )
            val world = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened && it.world.document.target === first
            } as CdpExecutionEvent.WorldOpened

            fixture.chrome.emitBrowser(
                "Target.targetCrashed",
                buildJsonObject { put("targetId", firstTargetId) },
            )
            fixture.listener.await {
                it is CdpExecutionEvent.WorldClosed &&
                    it.world === world.world &&
                    it.reason == CdpCloseReason.RENDERER_CRASHED
            }
            fixture.listener.await {
                it is CdpExecutionEvent.DocumentClosed &&
                    it.document === firstDocument.document &&
                    it.reason == CdpCloseReason.RENDERER_CRASHED
            }
            fixture.listener.await {
                it is CdpExecutionEvent.TargetClosed &&
                    it.target === first &&
                    it.reason == CdpCloseReason.RENDERER_CRASHED
            }

            expectExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN) {
                fixture.backend.registerWorld(first)
            }
            fixture.backend.navigate(second, "https://example.test/survivor")
            assertEquals(
                "https://example.test/survivor",
                fixture.chrome.requestsFor("Page.navigate").single()
                    .parameters()["url"]?.jsonPrimitive?.content,
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun targetSessionDetachRevokesEverything() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            val opened = fixture.createTargetWithDocument()
            val registration = fixture.backend.registerWorld(opened.target)
            navigate(fixture, opened.document, "loader-2", "https://example.test/")
            fixture.chrome.emitContextCreated(registration.worldName, 19, "unique-19")
            val world = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened
            } as CdpExecutionEvent.WorldOpened

            fixture.chrome.emitBrowser(
                "Target.detachedFromTarget",
                buildJsonObject { put("sessionId", fixture.chrome.currentSession) },
            )
            fixture.listener.await {
                it is CdpExecutionEvent.WorldClosed &&
                    it.world === world.world &&
                    it.reason == CdpCloseReason.SESSION_DETACHED
            }
            fixture.listener.await {
                it is CdpExecutionEvent.TargetClosed &&
                    it.reason == CdpCloseReason.SESSION_DETACHED
            }
            expectExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN) {
                fixture.backend.navigate(opened.target, "https://example.test/")
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun removingAWorldClosesInstancesAndRemovesOnlyItsScriptsAndBinding() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            val opened = fixture.createTargetWithDocument()
            val registration = fixture.backend.registerWorld(opened.target)
            fixture.backend.addDocumentStartScript(registration, "globalThis.cem = 1;")
            navigate(fixture, opened.document, "loader-2", "https://example.test/")
            fixture.chrome.emitContextCreated(registration.worldName, 19, "unique-19")
            val world = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened
            } as CdpExecutionEvent.WorldOpened

            assertTrue(fixture.backend.removeWorld(registration))
            fixture.listener.await {
                it is CdpExecutionEvent.WorldClosed &&
                    it.world === world.world &&
                    it.reason == CdpCloseReason.WORLD_REMOVED
            }
            assertEquals(
                1,
                fixture.chrome.requestsFor("Page.removeScriptToEvaluateOnNewDocument").size,
            )
            val removeBinding = fixture.chrome.requestsFor("Runtime.removeBinding").single()
            assertEquals(
                registration.bindingName,
                removeBinding.parameters()["name"]?.jsonPrimitive?.content,
            )
            expectExecutionFailure(CdpExecutionCode.WORLD_UNAVAILABLE) {
                fixture.backend.addDocumentStartScript(registration, "globalThis.after = true;")
            }
            assertFalse(fixture.backend.removeWorld(registration))
        } finally {
            fixture.close()
        }
    }

    /**
     * Navigates and waits for the document that the navigation opens.
     *
     * The known-document snapshot is taken before emitting: frame processing is
     * asynchronous, so a snapshot taken after the emit could already contain the
     * navigation's own DocumentOpened and would then wait for a later document
     * that never arrives.
     */
    private suspend fun navigate(
        fixture: ExecutionFixture,
        previous: CdpDocumentAuthority,
        loaderId: String,
        url: String,
    ): CdpDocumentAuthority {
        val known = fixture.listener.events()
            .filterIsInstance<CdpExecutionEvent.DocumentOpened>()
            .mapTo(HashSet()) { it.document }
        known += previous
        fixture.chrome.emitFrameNavigated(loaderId, url)
        val opened = fixture.listener.await {
            it is CdpExecutionEvent.DocumentOpened && it.document !in known
        } as CdpExecutionEvent.DocumentOpened
        return opened.document
    }
}
