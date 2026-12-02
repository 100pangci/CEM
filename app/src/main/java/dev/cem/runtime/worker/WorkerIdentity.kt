package dev.cem.runtime.worker

import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey

/**
 * Identity of exactly one worker realm.
 *
 * [installation] binds the extension installation id and monotonic generation,
 * so a worker for an older generation can never satisfy traffic addressed to a
 * newer one. [profile] separates normal and off-the-record profiles; the same
 * installation in two profiles is two independent worker realms.
 *
 * This is a value key only. It is intentionally not a registry entry and does
 * not by itself prove that the installation is enabled, permitted or current.
 */
internal data class WorkerKey(
    val installation: InstallationRef,
    val profile: ProfileKey,
) {
    override fun toString(): String =
        "WorkerKey(generation=${installation.generation}, profile=<opaque>)"
}

/**
 * In-memory declaration of a background worker owned by one installation
 * generation in one profile.
 *
 * [entryPoint] is opaque to the manager and is handed to the injected backend.
 * It is validated only for shape (non-empty, bounded, no control characters);
 * the caller remains responsible for resolving it through the installation's
 * immutable snapshot rather than through an untrusted extension payload.
 *
 * This object is not persisted. See [WorkerManager] for the persistence and
 * permission wiring gaps in this first slice.
 */
internal data class WorkerRegistration(
    val installation: InstallationRef,
    val profile: ProfileKey,
    val entryPoint: String,
) {
    val key: WorkerKey get() = WorkerKey(installation, profile)
}

/** One dispatched extension event. The payload is opaque to this state machine. */
internal data class WorkerEvent(
    val name: String,
    val payload: String = "",
)
