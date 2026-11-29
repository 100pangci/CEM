package dev.cem.runtime.install.nativebridge

/**
 * Optional bridge to the independently built `libcem_crx_id.so`.
 *
 * The native slice is compiled from the pinned Chromium `crx_file::id_util`
 * source plus a local SHA adapter. It never links to Chrome, never loads
 * `libchrome.so`, and does not grant extension execution. The Kotlin installer
 * remains the authoritative verifier; callers must treat `null` as "native
 * unavailable" and keep using the Java implementation.
 */
internal object ExtensionIdNative {
    private val loadError: Throwable? = try {
        System.loadLibrary("cem_crx_id")
        null
    } catch (error: UnsatisfiedLinkError) {
        error
    } catch (error: SecurityException) {
        error
    }

    val isAvailable: Boolean
        get() = loadError == null

    /** Sanitized load failure for internal diagnostics; null when loaded. */
    val failureReason: String?
        get() = loadError?.let { error ->
            val message = (error.message ?: "").replace('\n', ' ').take(120)
            "${error.javaClass.simpleName}: $message"
        }

    /** Returns null when the optional native library is unavailable. */
    fun deriveExtensionId(input: ByteArray): String? {
        if (!isAvailable) return null
        return nativeDeriveExtensionId(input)
    }

    /** Returns null when the optional native library is unavailable. */
    fun isValidExtensionId(id: String): Boolean? {
        if (!isAvailable) return null
        return nativeIsValidExtensionId(id)
    }

    private external fun nativeDeriveExtensionId(input: ByteArray): String?

    private external fun nativeIsValidExtensionId(id: String): Boolean
}
