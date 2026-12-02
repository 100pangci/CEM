package dev.cem.host.execution

import dev.cem.bridge.cdp.FakeCdpTransport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CdpExecutionBackendTest {
    @Test
    fun connectRejectsAnUnverifiedBuildAndClosesTheTransport() = runBlocking<Unit> {
        val transport = FakeCdpTransport()
        FakeChrome(transport, product = "Chrome/Other")
        try {
            CdpExecutionBackend.connect(
                transport,
                CdpExecutionGrant.hostCreatedDisposableTargets("Chrome/Expected"),
            )
            throw AssertionError("expected build mismatch")
        } catch (failure: CdpExecutionFailure) {
            assertEquals(CdpExecutionCode.BUILD_MISMATCH, failure.code)
        }
        assertEquals(1, transport.transportCloseCount)
    }

    @Test
    fun createsOnlyHostOwnedTargetsAndPublishesOpaqueAuthorities() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            val target = fixture.backend.createTarget()
            val targetOpened = fixture.listener.await {
                it is CdpExecutionEvent.TargetOpened
            } as CdpExecutionEvent.TargetOpened
            val documentOpened = fixture.listener.await {
                it is CdpExecutionEvent.DocumentOpened
            } as CdpExecutionEvent.DocumentOpened

            assertSame(target, targetOpened.target)
            assertSame(target, documentOpened.document.target)
            assertEquals(target.profile, documentOpened.document.profile)
            assertTrue(target.profile.incognito)
            assertTrue(documentOpened.document.isMainFrame)
            assertEquals("about:blank", documentOpened.document.observedUrl)
            assertTrue(UUID_PATTERN.matches(documentOpened.document.document.value))
            assertTrue(UUID_PATTERN.matches(documentOpened.document.frame.value))
            assertNotEquals("loader-1", documentOpened.document.document.value)
            assertNotEquals("frame-1", documentOpened.document.frame.value)

            assertEquals(
                listOf(
                    "Browser.getVersion",
                    "Target.createBrowserContext",
                    "Target.createTarget",
                    "Target.attachToTarget",
                    "Page.enable",
                    "Runtime.enable",
                    "Page.getFrameTree",
                ),
                fixture.chrome.methods,
            )
            assertTrue(fixture.chrome.unexpected.isEmpty())
            assertFalse(
                fixture.chrome.methods.any {
                    it in setOf(
                        "Target.getTargets",
                        "Target.setDiscoverTargets",
                        "Target.activateTarget",
                        "Page.createIsolatedWorld",
                    )
                },
            )
        } finally {
            fixture.close()
        }
        assertEquals(1, fixture.transport.transportCloseCount)
        assertTrue(
            fixture.listener.events().any {
                it is CdpExecutionEvent.TargetClosed &&
                    it.reason == CdpCloseReason.BACKEND_CLOSED
            },
        )
    }

    @Test
    fun enforcesTheTargetLimitBeforeCreatingAnotherBrowserContext() = runBlocking<Unit> {
        val fixture = newExecutionFixture(CdpExecutionBackend.Config(maxTargets = 1))
        try {
            fixture.backend.createTarget()
            expectExecutionFailure(CdpExecutionCode.TARGET_LIMIT) {
                fixture.backend.createTarget()
            }
            assertEquals(1, fixture.chrome.requestsFor("Target.createBrowserContext").size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun shutdownDisposesTheBrowserContextAndRevokesTheBackend() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            val target = fixture.backend.createTarget()
            val contextId = fixture.chrome.lastBrowserContextId
                ?: throw AssertionError("missing browser context")
            fixture.backend.shutdown()

            val disposal = fixture.chrome.requestsFor("Target.disposeBrowserContext").single()
            assertEquals(
                JsonPrimitive(contextId),
                disposal.parameters()["browserContextId"],
            )
            fixture.listener.await {
                it is CdpExecutionEvent.TargetClosed &&
                    it.reason == CdpCloseReason.BACKEND_CLOSED
            }
            expectExecutionFailure(CdpExecutionCode.EXECUTION_CLOSED) {
                fixture.backend.createTarget()
            }
            expectExecutionFailure(CdpExecutionCode.EXECUTION_CLOSED) {
                fixture.backend.navigate(target, "https://example.test/")
            }
            fixture.backend.shutdown()
            assertEquals(1, fixture.transport.transportCloseCount)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun reloadIsRestrictedToTheOwnedTargetSession() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            val target = fixture.backend.createTarget()
            fixture.backend.reload(target)

            val reload = fixture.chrome.requestsFor("Page.reload").single()
            assertEquals("session-1", reload["sessionId"]?.jsonPrimitive?.content)
            assertTrue(reload.parameters().isEmpty())
            expectExecutionFailure(CdpExecutionCode.AUTHORITY_UNKNOWN) {
                fixture.backend.reload(CdpTargetAuthority(Any(), 999, target.profile))
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun connectionLossRevokesEveryAuthorityWithoutReplayingCommands() = runBlocking<Unit> {
        val fixture = newExecutionFixture()
        try {
            fixture.createTargetWithDocument()
            fixture.transport.disconnect("gone")
            fixture.listener.await {
                it is CdpExecutionEvent.TargetClosed &&
                    it.reason == CdpCloseReason.CONNECTION_LOST
            }
            expectExecutionFailure(CdpExecutionCode.EXECUTION_CLOSED) {
                fixture.backend.createTarget()
            }
            assertTrue(fixture.chrome.requestsFor("Page.navigate").isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun closingOneTargetLeavesOtherOwnedTargetsUsable() = runBlocking<Unit> {
        val fixture = newExecutionFixture(CdpExecutionBackend.Config(maxTargets = 2))
        try {
            val first = fixture.backend.createTarget()
            val second = fixture.backend.createTarget()
            assertTrue(fixture.backend.closeTarget(first))
            assertFalse(fixture.backend.closeTarget(first))

            val disposal = fixture.chrome.requestsFor("Target.disposeBrowserContext").single()
            assertEquals(
                JsonPrimitive("browser-context-1"),
                disposal.parameters()["browserContextId"],
            )
            expectExecutionFailure(CdpExecutionCode.TARGET_UNKNOWN) {
                fixture.backend.navigate(first, "https://example.test/")
            }

            fixture.backend.navigate(second, "https://example.test/")
            val navigate = fixture.chrome.requestsFor("Page.navigate").single()
            assertEquals("session-2", navigate["sessionId"]?.jsonPrimitive?.content)
            assertEquals(
                "https://example.test/",
                navigate.parameters()["url"]?.jsonPrimitive?.content,
            )
        } finally {
            fixture.close()
        }
    }

    private companion object {
        val UUID_PATTERN = Regex(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
        )
    }
}
