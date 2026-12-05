package dev.cem.contract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityRegistryTest {
    private val build = HostBuildIdentity("com.android.chrome", "158.0.8127.42", 812704204, "a".repeat(64), "test-arm64")

    @Test
    fun productionRequiresBothImplementationAndHostVerificationForTheScenario() {
        val implemented = CapabilityRecord(
            implementation = CapabilityStatus.IMPLEMENTED,
            host = CapabilityStatus.VERIFIED,
            adaptedBuild = build,
            scenarios = setOf("main-frame.document_idle"),
        )
        val registry = CapabilityRegistry.from(mapOf(HostCapability.CONTENT_SCRIPT to implemented))

        val decision = registry.negotiate(
            listOf(CapabilityRequirement(HostCapability.CONTENT_SCRIPT, "main-frame.document_idle")),
        )

        assertFalse(decision.allowed)
        assertEquals(CapabilityStatus.IMPLEMENTED, decision.failures.single().status)
    }

    @Test
    fun localPlatformDoesNotAuthorizeBrowserDocumentOrContext() {
        val required = mapOf(
            "document.open.main_frame" to HostCapability.DOCUMENT_IDENTITY,
            "document.open.subframe" to HostCapability.FRAME_LIFECYCLE,
            "execution_context.bind" to HostCapability.ISOLATED_WORLD,
            "content_script.document_start" to HostCapability.DOCUMENT_START,
            "content_script.document_end" to HostCapability.DOCUMENT_END,
            "content_script.document_idle" to HostCapability.DOCUMENT_IDLE,
        )
        required.forEach { (scenario, capability) ->
            val decision = CapabilityRegistry.localPlatform.negotiate(listOf(CapabilityRequirement(capability, scenario)))
            assertFalse(scenario, decision.allowed)
            assertTrue(scenario, decision.failures.any { it.capability == capability })
        }
    }

    @Test
    fun verifiedCapabilityIsLimitedToRecordedScenarios() {
        val verified = CapabilityRecord(
            implementation = CapabilityStatus.VERIFIED,
            host = CapabilityStatus.VERIFIED,
            scenarios = setOf("main-frame.document_idle"),
        )
        val scoped = verified.copy(
            adaptedBuild = build,
            evidence = listOf(CapabilityEvidence(build, "main-frame.document_idle", "test evidence")),
        )
        val registry = CapabilityRegistry.from(mapOf(HostCapability.CONTENT_SCRIPT to scoped), build)
        val requirement = CapabilityRequirement(HostCapability.CONTENT_SCRIPT, "main-frame.document_idle")
        assertFalse(CapabilityRegistry.from(mapOf(HostCapability.CONTENT_SCRIPT to verified), build)
            .negotiate(listOf(requirement)).allowed)
        assertFalse(CapabilityRegistry.from(mapOf(HostCapability.CONTENT_SCRIPT to scoped), build.copy(versionCode = 42))
            .negotiate(listOf(requirement)).allowed)

        assertTrue(registry.negotiate(listOf(CapabilityRequirement(HostCapability.CONTENT_SCRIPT, "main-frame.document_idle"))).allowed)
        val outsideScope = registry.negotiate(listOf(CapabilityRequirement(HostCapability.CONTENT_SCRIPT, "oopif.document_start")))
        assertFalse(outsideScope.allowed)
        assertEquals("scenario 'oopif.document_start' is not verified", outsideScope.failures.single().reason)
    }

    @Test
    fun dependenciesAreNegotiatedAndCyclesFailClosed() {
        val root = CapabilityRecord(
            implementation = CapabilityStatus.VERIFIED,
            host = CapabilityStatus.VERIFIED,
            dependencies = setOf(HostCapability.DOCUMENT_IDENTITY),
            scenarios = setOf("main-frame.document_idle"),
        )
        val dependency = CapabilityRecord(
            implementation = CapabilityStatus.VERIFIED,
            host = CapabilityStatus.HOST_UNAVAILABLE,
            scenarios = setOf("main-frame.document_idle"),
            unavailableReason = "target build has no trusted document token",
        )
        val registry = CapabilityRegistry.from(
            mapOf(
                HostCapability.CONTENT_SCRIPT to root,
                HostCapability.DOCUMENT_IDENTITY to dependency,
            ),
        )

        val decision = registry.negotiate(listOf(CapabilityRequirement(HostCapability.CONTENT_SCRIPT, "main-frame.document_idle")))
        assertFalse(decision.allowed)
        assertTrue(decision.failures.any { it.capability == HostCapability.DOCUMENT_IDENTITY && it.reason.contains("trusted document token") })

        val cyclic = CapabilityRegistry.from(
            mapOf(
                HostCapability.CONTENT_SCRIPT to root.copy(dependencies = setOf(HostCapability.DOCUMENT_IDENTITY)),
                HostCapability.DOCUMENT_IDENTITY to dependency.copy(dependencies = setOf(HostCapability.CONTENT_SCRIPT)),
            ),
        )
        assertFalse(cyclic.negotiate(listOf(CapabilityRequirement(HostCapability.CONTENT_SCRIPT, "main-frame.document_idle"))).allowed)
    }

    @Test
    fun chromeExecLabOnlyAuthorizesTheScenariosTheModuleHostObserves() {
        val lab = CapabilityRegistry.chromeExecLab
        val observed = listOf(
            CapabilityRequirement(HostCapability.TAB_LIFECYCLE, "document.open.main_frame", CapabilityMode.EXPERIMENTAL),
            CapabilityRequirement(HostCapability.CONTENT_SCRIPT, "content_script.document_start", CapabilityMode.EXPERIMENTAL),
            CapabilityRequirement(HostCapability.DOCUMENT_START, "content_script.document_start", CapabilityMode.EXPERIMENTAL),
            CapabilityRequirement(HostCapability.DOCUMENT_END, "content_script.document_end", CapabilityMode.EXPERIMENTAL),
            CapabilityRequirement(HostCapability.DOCUMENT_IDLE, "content_script.document_idle", CapabilityMode.EXPERIMENTAL),
            CapabilityRequirement(HostCapability.ISOLATED_WORLD, "execution_context.bind", CapabilityMode.EXPERIMENTAL),
            CapabilityRequirement(HostCapability.RUNTIME_MESSAGING, "execution_context.bind", CapabilityMode.EXPERIMENTAL),
            CapabilityRequirement(HostCapability.API_DISPATCH, "api.storage.local", CapabilityMode.EXPERIMENTAL),
            CapabilityRequirement(HostCapability.STORAGE_API, "api.storage.local", CapabilityMode.EXPERIMENTAL),
        )
        assertTrue(lab.negotiate(observed).allowed)

        // Production mode never accepts the lab: these records are not VERIFIED for any build.
        assertFalse(lab.negotiate(observed.map { it.copy(mode = CapabilityMode.PRODUCTION) }).allowed)

        // Scenarios the module host cannot observe stay refused even in experimental mode.
        val unobserved = listOf(
            CapabilityRequirement(HostCapability.CONTENT_SCRIPT, "content_script.css", CapabilityMode.EXPERIMENTAL),
            CapabilityRequirement(HostCapability.DNR_RULE_ENGINE, "api.declarativeNetRequest", CapabilityMode.EXPERIMENTAL),
            CapabilityRequirement(HostCapability.WORKER_EXECUTION, "worker.execute", CapabilityMode.EXPERIMENTAL),
        )
        unobserved.forEach { requirement ->
            val decision = lab.negotiate(listOf(requirement))
            assertFalse(requirement.capability.name, decision.allowed)
        }
    }

    @Test
    fun experimentalModeStillRequiresExplicitExperimentalHostSupport() {
        val record = CapabilityRecord(
            implementation = CapabilityStatus.EXPERIMENTAL,
            host = CapabilityStatus.EXPERIMENTAL,
            scenarios = setOf("debug-fixture"),
        )
        val registry = CapabilityRegistry.from(mapOf(HostCapability.ISOLATED_WORLD to record))

        assertFalse(registry.negotiate(listOf(CapabilityRequirement(HostCapability.ISOLATED_WORLD, "debug-fixture"))).allowed)
        assertTrue(
            registry.negotiate(
                listOf(CapabilityRequirement(HostCapability.ISOLATED_WORLD, "debug-fixture", CapabilityMode.EXPERIMENTAL)),
            ).allowed,
        )
    }
}
