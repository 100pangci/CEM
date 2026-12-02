package dev.cem.host.execution

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CdpExecutionSecurityTest {
    @Test
    fun navigationAcceptsOnlyHttpAndHttpsDestinations() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            val opened = fixture.createTargetWithDocument()
            val invalid = listOf(
                "javascript:alert(1)",
                "data:text/html,<script>alert(1)</script>",
                "file:///data/local/tmp/page.html",
                "chrome://settings",
                "about:blank",
                "https://user:pw@example.test/",
                "https://",
                "https://example.test/\u0000",
            )
            for (url in invalid) {
                expectExecutionFailure(CdpExecutionCode.URL_UNSUPPORTED) {
                    fixture.backend.navigate(opened.target, url)
                }
            }
            assertTrue(fixture.chrome.requestsFor("Page.navigate").isEmpty())

            fixture.backend.navigate(opened.target, "https://example.test/a?q=1")
            val navigate = fixture.chrome.requestsFor("Page.navigate").single()
            assertEquals(
                "https://example.test/a?q=1",
                navigate.parameters()["url"]?.jsonPrimitive?.content,
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun documentStartScriptsAndDeliveryPayloadsAreBoundedAndTyped() = runBlocking<Unit> {
        val fixture = newExecutionFixture(
            CdpExecutionBackend.Config(
                maxScriptChars = 16,
                maxBindingPayloadChars = 32,
            ),
        )
        try {
            val opened = fixture.createTargetWithDocument()
            val registration = fixture.backend.registerWorld(opened.target)
            expectExecutionFailure(CdpExecutionCode.SCRIPT_LIMIT) {
                fixture.backend.addDocumentStartScript(registration, "")
            }
            expectExecutionFailure(CdpExecutionCode.SCRIPT_LIMIT) {
                fixture.backend.addDocumentStartScript(registration, "x".repeat(17))
            }
            assertTrue(
                fixture.chrome.requestsFor("Page.addScriptToEvaluateOnNewDocument").isEmpty(),
            )

            val script = fixture.backend.addDocumentStartScript(registration, "globalThis.a=1")
            assertTrue(fixture.backend.removeScript(script))
            assertEquals(
                1,
                fixture.chrome.requestsFor("Page.removeScriptToEvaluateOnNewDocument").size,
            )
            assertFalse(fixture.backend.removeScript(script))

            fixture.chrome.emitFrameNavigated("loader-2", "https://example.test/")
            val document = fixture.listener.await {
                it is CdpExecutionEvent.DocumentOpened && it.document !== opened.document
            } as CdpExecutionEvent.DocumentOpened
            fixture.chrome.emitContextCreated(registration.worldName, 19, "unique-19")
            val world = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened
            } as CdpExecutionEvent.WorldOpened
            assertSame(document.document, world.world.document)

            expectExecutionFailure(CdpExecutionCode.PAYLOAD_INVALID) {
                fixture.backend.deliver(world.world, "{not json")
            }
            expectExecutionFailure(CdpExecutionCode.PAYLOAD_INVALID) {
                fixture.backend.deliver(world.world, "\"${"x".repeat(40)}\"")
            }
            expectExecutionFailure(CdpExecutionCode.PAYLOAD_INVALID) {
                fixture.backend.deliver(world.world, "{});alert(1);//")
            }
            assertTrue(fixture.chrome.requestsFor("Runtime.evaluate").isEmpty())

            assertTrue(fixture.backend.deliver(world.world, """{"ok":true}"""))
            val evaluate = fixture.chrome.requestsFor("Runtime.evaluate").single()
            assertEquals(
                "globalThis[\"${registration.receiverName}\"]({\"ok\":true})",
                evaluate.parameters()["expression"]?.jsonPrimitive?.content,
            )

            fixture.chrome.evaluateReturnsException = true
            assertFalse(fixture.backend.deliver(world.world, "{}"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun commandSurfaceIsFixedAndEvaluationUsesOnlyAttestedUniqueContexts() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            val opened = fixture.createTargetWithDocument()
            val registration = fixture.backend.registerWorld(opened.target)
            val script = fixture.backend.addDocumentStartScript(registration, "globalThis.a=1;")
            fixture.chrome.emitFrameNavigated("loader-2", "https://example.test/")
            fixture.listener.await {
                it is CdpExecutionEvent.DocumentOpened
            }
            fixture.chrome.emitContextCreated(registration.worldName, 19, "unique-19")
            val world = fixture.listener.await {
                it is CdpExecutionEvent.WorldOpened
            } as CdpExecutionEvent.WorldOpened
            fixture.chrome.emitBindingCalled(19, registration.bindingName, """{"id":"1"}""")
            fixture.backend.deliver(world.world, """{"id":"1"}""")
            fixture.backend.removeScript(script)
            fixture.backend.removeWorld(registration)
            fixture.backend.closeTarget(opened.target)

            assertTrue(fixture.chrome.unexpected.isEmpty())
            val allowed = setOf(
                "Browser.getVersion",
                "Target.createBrowserContext",
                "Target.createTarget",
                "Target.attachToTarget",
                "Target.disposeBrowserContext",
                "Page.enable",
                "Runtime.enable",
                "Page.getFrameTree",
                "Page.navigate",
                "Page.reload",
                "Page.addScriptToEvaluateOnNewDocument",
                "Page.removeScriptToEvaluateOnNewDocument",
                "Runtime.addBinding",
                "Runtime.removeBinding",
                "Runtime.evaluate",
            )
            assertTrue(fixture.chrome.methods.all { it in allowed })
            assertTrue(
                fixture.chrome.methods.none {
                    it in setOf(
                        "Target.getTargets",
                        "Target.setDiscoverTargets",
                        "Target.activateTarget",
                        "Target.closeTarget",
                        "Page.createIsolatedWorld",
                    )
                },
            )
            assertEquals(
                1,
                fixture.chrome.requestsFor("Target.attachToTarget")
                    .map { it.parameters()["targetId"] }
                    .distinct()
                    .size,
            )
            assertTrue(
                fixture.chrome.requestsFor("Runtime.addBinding").all {
                    it.parameters().containsKey("executionContextName")
                },
            )
            assertTrue(
                fixture.chrome.requestsFor("Page.addScriptToEvaluateOnNewDocument").all {
                    it.parameters().containsKey("worldName")
                },
            )
            val evaluations = fixture.chrome.requestsFor("Runtime.evaluate")
            assertEquals(1, evaluations.size)
            for (evaluation in evaluations) {
                assertEquals(
                    "unique-19",
                    evaluation.parameters()["uniqueContextId"]?.jsonPrimitive?.content,
                )
                assertFalse(evaluation.parameters().containsKey("contextId"))
                assertEquals(
                    "true",
                    evaluation.parameters()["returnByValue"]?.jsonPrimitive?.content,
                )
            }
        } finally {
            fixture.close()
        }
    }
}
