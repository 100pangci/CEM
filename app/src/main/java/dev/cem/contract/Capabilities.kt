package dev.cem.contract

import java.util.Collections

/** Stable capability identifiers shared by Runtime, Host, IPC and diagnostics. */
enum class HostCapability {
    TAB_LIFECYCLE,
    TARGET_IDENTITY,
    PROFILE_IDENTITY,
    DOCUMENT_IDENTITY,
    FRAME_LIFECYCLE,
    ISOLATED_WORLD,
    MULTIPLE_WORLDS,
    CONTENT_SCRIPT,
    DOCUMENT_START,
    DOCUMENT_END,
    DOCUMENT_IDLE,
    CSS_INJECTION,
    RUNTIME_MESSAGING,
    MESSAGE_ROUTING,
    API_DISPATCH,
    STORAGE_API,
    EXTENSION_RESOURCE,
    EXTENSION_ORIGIN,
    POPUP,
    OPTIONS_PAGE,
    WORKER_EXECUTION,
    WORKER_LIFECYCLE,
    USER_SCRIPTS,
    DYNAMIC_SCRIPT_REGISTRATION,
    REQUEST_OBSERVATION,
    REQUEST_BLOCKING,
    REQUEST_REDIRECT,
    REQUEST_HEADER_MODIFICATION,
    DNR,
    DNR_RULE_ENGINE,
    NATIVE_EXTENSION_INTEGRATION,
}

/** Code presence, host support and test evidence are intentionally separate facts. */
enum class CapabilityStatus {
    NOT_IMPLEMENTED,
    IMPLEMENTED,
    HOST_UNAVAILABLE,
    EXPERIMENTAL,
    VERIFIED,
    UNSUPPORTED,
}

enum class CapabilityMode { PRODUCTION, EXPERIMENTAL }

/** Identifies the exact browser build to which host evidence applies. */
data class HostBuildIdentity(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val signerSha256: String,
    val abi: String,
) {
    init {
        require(packageName.isNotBlank())
        require(versionName.isNotBlank())
        require(versionCode >= 0L)
        require(signerSha256.matches(Regex("[0-9a-fA-F]{64}")))
        require(abi.isNotBlank())
    }
}

/** Evidence is descriptive only; an evidence string cannot by itself change a status. */
data class CapabilityEvidence(
    val build: HostBuildIdentity?,
    val scope: String,
    val reference: String,
    val limitations: Set<String> = emptySet(),
) {
    init {
        require(scope.isNotBlank())
        require(reference.isNotBlank())
    }
}

data class CapabilityRecord(
    val implementation: CapabilityStatus = CapabilityStatus.NOT_IMPLEMENTED,
    val host: CapabilityStatus = CapabilityStatus.HOST_UNAVAILABLE,
    val adaptedBuild: HostBuildIdentity? = null,
    val dependencies: Set<HostCapability> = emptySet(),
    val scenarios: Set<String> = emptySet(),
    val evidence: List<CapabilityEvidence> = emptyList(),
    val limitations: Set<String> = emptySet(),
    val unavailableReason: String? = null,
)

data class CapabilityRequirement(
    val capability: HostCapability,
    val scenario: String,
    val mode: CapabilityMode = CapabilityMode.PRODUCTION,
) {
    init { require(scenario.isNotBlank()) }
}

data class CapabilityFailure(
    val capability: HostCapability,
    val status: CapabilityStatus,
    val reason: String,
)

data class CapabilityDecision(val allowed: Boolean, val failures: List<CapabilityFailure>)

/**
 * Immutable, per-build capability snapshot. Missing entries fail closed. Production requires both
 * CEM implementation and the matching host path to be verified; experimental paths are explicit.
 */
internal class CapabilityRegistry private constructor(
    private val build: HostBuildIdentity?,
    records: Map<HostCapability, CapabilityRecord>,
) {
    private val records: Map<HostCapability, CapabilityRecord> = records.mapValues { (_, record) ->
        record.copy(
            dependencies = immutableSet(record.dependencies),
            scenarios = immutableSet(record.scenarios),
            evidence = Collections.unmodifiableList(record.evidence.map {
                it.copy(limitations = immutableSet(it.limitations))
            }),
            limitations = immutableSet(record.limitations),
        )
    }.toMap()

    operator fun get(capability: HostCapability): CapabilityRecord = records[capability] ?: CapabilityRecord()

    fun snapshot(): Map<HostCapability, CapabilityRecord> = HostCapability.entries.associateWith(::get)

    fun negotiate(requirements: Collection<CapabilityRequirement>): CapabilityDecision {
        val failures = linkedMapOf<Pair<HostCapability, String>, CapabilityFailure>()
        val visiting = hashSetOf<HostCapability>()
        val evaluated = hashSetOf<CapabilityRequirement>()
        fun visit(requirement: CapabilityRequirement) {
            val capability = requirement.capability
            if (requirement in evaluated) return
            if (!visiting.add(capability)) {
                failures.putIfAbsent(
                    capability to "dependency-cycle",
                    CapabilityFailure(capability, CapabilityStatus.UNSUPPORTED, "capability dependency cycle"),
                )
                return
            }
            val record = get(capability)
            val implementationOk = when (requirement.mode) {
                CapabilityMode.PRODUCTION -> record.implementation == CapabilityStatus.VERIFIED
                CapabilityMode.EXPERIMENTAL -> record.implementation in setOf(
                    CapabilityStatus.IMPLEMENTED,
                    CapabilityStatus.EXPERIMENTAL,
                    CapabilityStatus.VERIFIED,
                )
            }
            val hostOk = when (requirement.mode) {
                CapabilityMode.PRODUCTION -> record.host == CapabilityStatus.VERIFIED
                CapabilityMode.EXPERIMENTAL -> record.host in setOf(
                    CapabilityStatus.EXPERIMENTAL,
                    CapabilityStatus.VERIFIED,
                )
            }
            if (!implementationOk) {
                val reason = record.unavailableReason ?: "CEM implementation is ${record.implementation}"
                failures.putIfAbsent(capability to "implementation", CapabilityFailure(capability, record.implementation, reason))
            }
            if (!hostOk) {
                val reason = record.unavailableReason ?: "host support is ${record.host}"
                failures.putIfAbsent(capability to "host", CapabilityFailure(capability, record.host, reason))
            }
            if (requirement.scenario !in record.scenarios) {
                failures.putIfAbsent(
                    capability to "scenario",
                    CapabilityFailure(capability, record.host, "scenario '${requirement.scenario}' is not verified"),
                )
            }
            if (requirement.mode == CapabilityMode.PRODUCTION && implementationOk && hostOk &&
                requirement.scenario in record.scenarios &&
                (build == null || record.adaptedBuild != build ||
                    record.evidence.none { it.build == build && it.scope == requirement.scenario })
            ) {
                failures.putIfAbsent(
                    capability to "evidence",
                    CapabilityFailure(capability, CapabilityStatus.HOST_UNAVAILABLE, "no evidence for this build and scenario"),
                )
            }
            record.dependencies.forEach { dependency ->
                visit(requirement.copy(capability = dependency))
            }
            visiting.remove(capability)
            evaluated.add(requirement)
        }
        requirements.forEach(::visit)
        return CapabilityDecision(failures.isEmpty(), failures.values.toList())
    }

    companion object {
        val production: CapabilityRegistry = CapabilityRegistry(null, emptyMap())

        /**
         * Debug-only records for the module-side Chrome execution lab (`cemChromeExecLab=true`).
         *
         * Every record is EXPERIMENTAL and limited to the exact call scenarios the module host
         * can observe. Selecting this registry is a compile-time decision; it never upgrades a
         * production build, never claims a VERIFIED host, and never substitutes for the browser's
         * own sandbox, site isolation or extension permission checks.
         */
        val chromeExecLab: CapabilityRegistry = from(buildMap {
            fun record(capability: HostCapability, vararg scenarios: String) {
                put(
                    capability,
                    CapabilityRecord(
                        implementation = CapabilityStatus.EXPERIMENTAL,
                        host = CapabilityStatus.EXPERIMENTAL,
                        scenarios = scenarios.toSet(),
                        limitations = setOf("debug-only module side execution lab"),
                    ),
                )
            }
            record(HostCapability.TAB_LIFECYCLE, "document.open.main_frame")
            record(HostCapability.TARGET_IDENTITY, "document.open.main_frame", "execution_context.bind")
            record(HostCapability.PROFILE_IDENTITY, "document.open.main_frame", "execution_context.bind")
            record(HostCapability.DOCUMENT_IDENTITY, "document.open.main_frame", "execution_context.bind")
            record(HostCapability.FRAME_LIFECYCLE, "document.open.main_frame", "execution_context.bind")
            record(HostCapability.ISOLATED_WORLD, "execution_context.bind",
                "content_script.document_start", "content_script.document_end", "content_script.document_idle")
            record(HostCapability.MULTIPLE_WORLDS, "execution_context.bind",
                "content_script.document_start", "content_script.document_end", "content_script.document_idle")
            record(HostCapability.CONTENT_SCRIPT, "document.open.main_frame",
                "content_script.document_start", "content_script.document_end", "content_script.document_idle")
            record(HostCapability.EXTENSION_RESOURCE,
                "content_script.document_start", "content_script.document_end", "content_script.document_idle")
            record(HostCapability.DOCUMENT_START, "content_script.document_start")
            record(HostCapability.DOCUMENT_END, "content_script.document_end")
            record(HostCapability.DOCUMENT_IDLE, "content_script.document_idle")
            record(HostCapability.RUNTIME_MESSAGING, "execution_context.bind", "api.storage.local")
            record(HostCapability.MESSAGE_ROUTING, "execution_context.bind")
            record(HostCapability.API_DISPATCH, "api.storage.local")
            record(HostCapability.STORAGE_API, "api.storage.local")
        })

        val localPlatform: CapabilityRegistry = from(
            listOf(
                HostCapability.CONTENT_SCRIPT,
                HostCapability.API_DISPATCH,
                HostCapability.STORAGE_API,
                HostCapability.EXTENSION_RESOURCE,
                HostCapability.MESSAGE_ROUTING,
                HostCapability.WORKER_LIFECYCLE,
                HostCapability.DNR_RULE_ENGINE,
            ).associateWith { CapabilityRecord(implementation = CapabilityStatus.IMPLEMENTED) },
        )

        internal fun from(
            records: Map<HostCapability, CapabilityRecord>,
            build: HostBuildIdentity? = null,
        ): CapabilityRegistry = CapabilityRegistry(build, records)

        private fun <T> immutableSet(values: Set<T>): Set<T> =
            Collections.unmodifiableSet(LinkedHashSet(values))
    }
}
