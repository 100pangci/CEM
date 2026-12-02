package dev.cem.runtime.api

import dev.cem.contract.ExecutionScope
import dev.cem.contract.InstallationRef
import dev.cem.runtime.locale.LocalizedExtension
import dev.cem.runtime.storage.StoragePartition
import kotlinx.serialization.json.JsonObject

/**
 * Trusted, host-constructed view of one bound execution context. It is an adapter implemented by
 * the runtime owner; no field here may be selected by extension payloads.
 */
internal interface ExtensionApiCaller : LocalizedExtension {
    val scope: ExecutionScope
    val storagePartition: StoragePartition

    /**
     * True only for trusted extension contexts (extension pages and service workers). Content
     * scripts and web documents are untrusted, matching Chrome's storage access-level model.
     */
    val trustedContext: Boolean

    /**
     * A host-verified `chrome-extension://<id>/` base for `runtime.getURL`, or null while CEM
     * cannot prove an extension resource origin. The default is deliberately null: callers must
     * opt in with a verified value instead of inheriting a claimed URL scheme.
     */
    val extensionResourceBase: String? get() = null

    /** Bound to the installed snapshot for this caller's installation generation. */
    fun hasExtensionResource(path: String): Boolean

    override val installation: InstallationRef
        get() = scope.installation

    val extensionId: String
        get() = scope.installation.installation.extensionId
}
