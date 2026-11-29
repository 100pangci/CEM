package dev.cem.runtime.storage

import java.util.UUID

private const val MAX_EXTENSION_ID_CHARS = 128
private val EXTENSION_ID_PATTERN = Regex("[a-z0-9_-]+")

/**
 * Storage namespace for one persistent browser profile and one extension.
 *
 * [profileId] must be a stable identifier supplied by the host adapter, never a value chosen by
 * page JavaScript. The same applies to [extensionId]. Off-the-record profiles must be rejected by
 * the dispatcher before a partition is created: this storage class has no incognito mode and
 * persists every partition it is given.
 *
 * [extensionId] is deliberately restricted to lowercase ASCII letters, digits, `_` and `-`. This
 * prevents path traversal, keeps the derived on-disk name stable on case-insensitive filesystems,
 * and matches the shape of Chrome extension IDs while still allowing internal fixture ids.
 * Uppercase letters are rejected because `Ext` and `ext` would map to the same directory on
 * Windows and macOS.
 */
internal data class StoragePartition(
    val profileId: UUID,
    val extensionId: String,
) {
    init {
        requireValidExtensionId(extensionId)
    }

    internal val directoryName: String
        get() = extensionDirectoryName(extensionId)

    override fun toString(): String =
        "StoragePartition(profileId=$profileId, extensionId=$extensionId)"
}

/**
 * Validates an extension id that will be used as one path component below the storage root.
 *
 * The accepted character set cannot express `.`, `/`, `\`, drive prefixes or NUL, so an id can
 * never escape its partition directory. The length bound is a sanity limit, not a security
 * boundary on its own.
 */
internal fun requireValidExtensionId(extensionId: String) {
    require(extensionId.length in 1..MAX_EXTENSION_ID_CHARS) {
        "extensionId must contain 1 to $MAX_EXTENSION_ID_CHARS characters"
    }
    require(EXTENSION_ID_PATTERN.matches(extensionId)) {
        "extensionId must contain only lowercase letters, digits, '_' and '-'"
    }
}

/** Directory name used for an extension below a profile directory. */
internal fun extensionDirectoryName(extensionId: String): String {
    requireValidExtensionId(extensionId)
    return "ext-$extensionId"
}
