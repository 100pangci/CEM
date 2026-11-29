package dev.cem.runtime.install

/**
 * Path, identifier and snapshot-name grammar shared by every installer source.
 *
 * Extension payload paths are never used to create or open filesystem paths.
 * They are only keys inside a sealed snapshot, so the main concerns are logical
 * traversal, ambiguity and conflicting aliases.
 */
internal object InstallPaths {
    private val EXTENSION_ID = Regex("[a-p]{32}")
    private val INSTALLATION_ID = Regex("[0-9a-f]{32}")
    private val SNAPSHOT_NAME = Regex("snapshot-[1-9][0-9]{0,18}\\.snap")
    private val KEY_FINGERPRINT = Regex("[0-9a-f]{64}")

    fun isExtensionId(value: String): Boolean = EXTENSION_ID.matches(value)

    fun requireExtensionId(value: String): String {
        if (!isExtensionId(value)) {
            throw InstallException(
                InstallFailure.INVALID_ARGUMENT,
                "extension id must be 32 characters in the range a..p",
            )
        }
        return value
    }

    fun isInstallationId(value: String): Boolean = INSTALLATION_ID.matches(value)

    fun isSnapshotName(value: String): Boolean = SNAPSHOT_NAME.matches(value)

    fun isKeyFingerprint(value: String): Boolean = KEY_FINGERPRINT.matches(value)

    /** Validates a payload path used by `readText` or stored in a snapshot. */
    fun normalizeFilePath(raw: String, limits: InstallLimits): String {
        if (raw.isEmpty()) {
            throw invalidPath("file path must not be empty")
        }
        if (raw.endsWith('/')) {
            throw invalidPath("file path must not end with '/'")
        }
        return validate(raw, limits)
    }

    /** Validates a ZIP entry path. Directory entries may end with a single '/'. */
    fun normalizeArchivePath(
        raw: String,
        isDirectory: Boolean,
        limits: InstallLimits,
    ): String {
        if (raw.isEmpty()) {
            throw invalidPath("archive entry name must not be empty")
        }
        var candidate = raw
        if (isDirectory) {
            if (!candidate.endsWith('/')) {
                throw invalidPath("directory entry must end with '/'")
            }
            candidate = candidate.dropLast(1)
        } else if (candidate.endsWith('/')) {
            throw invalidPath("file entry must not end with '/'")
        }
        if (candidate.isEmpty()) {
            throw invalidPath("archive entry name must not be empty")
        }
        return validate(candidate, limits)
    }

    /**
     * Validates a single name reported by a filesystem iterator. Filesystem
     * names can never contain a separator, but the remaining rules keep payload
     * paths consistent across ZIP and unpacked sources.
     */
    fun requireFileName(name: String, limits: InstallLimits): String {
        if (name.isEmpty() || name == "." || name == "..") {
            throw invalidPath("filesystem entry name is not valid")
        }
        if (name.contains('/') || name.contains('\\')) {
            throw invalidPath("filesystem entry name contains a separator")
        }
        if (name.length > limits.maxPathChars) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "filesystem entry name exceeds ${limits.maxPathChars} characters",
            )
        }
        if (name.any { it.isISOControl() || it.isWhitespace() }) {
            throw invalidPath("filesystem entry name contains whitespace or control characters")
        }
        return name
    }

    private fun validate(
        candidate: String,
        limits: InstallLimits,
    ): String {
        if (candidate.length > limits.maxPathChars) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "path exceeds ${limits.maxPathChars} characters",
            )
        }
        if (candidate.startsWith('/')) {
            throw invalidPath("path must be relative")
        }
        if (candidate.any { it.isISOControl() || it.isWhitespace() }) {
            throw invalidPath("path contains whitespace or control characters")
        }
        if (candidate.contains('\\') || candidate.contains(':') ||
            candidate.contains('?') || candidate.contains('#')
        ) {
            throw invalidPath("path contains a forbidden character")
        }
        val segments = candidate.split('/')
        if (segments.size > limits.maxPathComponents) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "path exceeds ${limits.maxPathComponents} components",
            )
        }
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                throw invalidPath("path contains an empty, '.' or '..' segment")
            }
        }
        return candidate
    }

    private fun invalidPath(message: String): InstallException =
        InstallException(InstallFailure.INVALID_PATH, message)
}
