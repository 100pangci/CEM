package dev.cem.runtime.locale

import dev.cem.contract.InstallationRef
import kotlinx.serialization.json.JsonObject

/**
 * The minimum identity and read-only resource view needed to resolve an extension's own
 * `_locales` catalogs. Implementations must bind reads to [installation] and the extension's
 * signed snapshot, never to a caller-supplied path or a later installation generation.
 */
internal interface LocalizedExtension {
    val installation: InstallationRef
    val manifestJson: JsonObject

    /** Returns at most [maxBytes], or null when the path is absent or larger than the limit. */
    fun readExtensionResource(path: String, maxBytes: Long): ByteArray?
}
