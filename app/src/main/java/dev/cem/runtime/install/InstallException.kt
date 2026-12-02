package dev.cem.runtime.install

import dev.cem.runtime.manifest.ManifestIssue
import java.io.IOException

/**
 * Stable, machine-readable reason an installation operation failed.
 *
 * The failure enum is intentionally coarse. Callers may map it to a user-facing
 * message, but must not expose internal paths or manifest text.
 */
internal enum class InstallFailure {
    INVALID_ROOT,
    UNSUPPORTED_SOURCE,
    INVALID_ARGUMENT,
    NOT_FOUND,
    ALREADY_INSTALLED,
    INVALID_ARCHIVE,
    INVALID_CRX,
    CRX_SIGNATURE_REJECTED,
    STORE_UNAVAILABLE,
    STORE_NO_UPDATE,
    STORE_DNS,
    STORE_TIMEOUT,
    STORE_TLS,
    STORE_NETWORK,
    INVALID_PATH,
    DUPLICATE_PATH,
    PATH_CONFLICT,
    LIMIT_EXCEEDED,
    INSUFFICIENT_SPACE,
    STORE_QUOTA_EXCEEDED,
    MISSING_MANIFEST,
    MANIFEST_REJECTED,
    INVALID_KEY,
    UNSUPPORTED_PERMISSION,
    UNGRANTED_PERMISSION,
    RELEASE_IDENTITY_MISMATCH,
    UPDATE_TARGET_CHANGED,
    VERSION_NOT_NEWER,
    CORRUPT_STATE,
    INVALID_TEXT,
    IO,
}

/** Content, state or I/O failure during an installation operation. */
internal class InstallException(
    val failure: InstallFailure,
    message: String,
    cause: Throwable? = null,
    val manifestIssues: List<ManifestIssue> = emptyList(),
) : IOException(message, cause)
