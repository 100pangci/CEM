package dev.cem.runtime.install

internal enum class InstallSource {
    ZIP,
    UNPACKED,
    SIGNED_CRX,
    CHROME_WEB_STORE,
    ;

    val isSigned: Boolean get() = this == SIGNED_CRX || this == CHROME_WEB_STORE
}

/** Proof recorded at import, not a claim read from manifest.json. */
internal data class VerifiedRelease(
    val packageSha256: String,
    val publisherKeySha256: String?,
)
