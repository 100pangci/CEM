package dev.cem.runtime.install.nativebridge

import dev.cem.runtime.install.InstallSupport

/**
 * Manager-side, in-process diagnostic for the optional native ID slice.
 *
 * It is deliberately not a Binder/provider method and must not be exposed over
 * IPC. It only compares the Java verifier with the optional native library on
 * public upstream test vectors; it does not install, enable, or execute an
 * extension.
 */
internal data class NativeIdDiagnostic(
    val available: Boolean,
    val failureReason: String?,
    val vectorCount: Int,
    val javaMatches: Int,
    val nativeMatches: Int,
    val validChecks: Int,
    val invalidChecks: Int,
) {
    val passed: Boolean
        get() = vectorCount > 0 && javaMatches == vectorCount &&
            (!available || (nativeMatches == vectorCount && validChecks > 0 && invalidChecks > 0))

    fun summary(): String = buildString {
        append("native=")
        append(if (available) "available" else "unavailable")
        append("; java=")
        append(javaMatches).append('/').append(vectorCount)
        if (available) {
            append("; native=").append(nativeMatches).append('/').append(vectorCount)
            append("; valid+=").append(validChecks)
            append("; invalid-=").append(invalidChecks)
        }
        failureReason?.let { append("; reason=").append(it) }
    }
}

internal object NativeExtensionIdDiagnostic {
    private data class Vector(val name: String, val input: ByteArray, val expected: String)

    // Official vectors from components/crx_file/id_util_unittest.cc at the
    // pinned tag. Keep this list small: it is an internal smoke test, not the
    // installer's source of truth.
    private val VECTORS = listOf(
        Vector(
            "public_key_info",
            hexToBytes(
                "30819f300d06092a864886f70d010101050003818d0030818902818100" +
                    "b87f2b20dc7c9b0cdc5161990d360fd46688085584d53abf2ba464857b0c" +
                    "04133f8df4bc380d49fe6bc45ab040533ad766090f9e367430da8a314f1f" +
                    "1450d7c7209417de4eb9575e7e0ae5b2657a894eb647ff1cbdb73813af47" +
                    "85843233f31749bfe996d0d6146f138dc5fc2c72baacea7e185356a683a2" +
                    "ce9393e71f0fe60f0203010001",
            ),
            "melddjfinppjdikinhbgehiennejpfhp",
        ),
        Vector("ascii_test", "test".toByteArray(Charsets.US_ASCII), "jpignaibiiemhngfjkcpokkamffknabf"),
        Vector("ascii_underscore", "_".toByteArray(Charsets.US_ASCII), "ncocknphbhhlhkikpnnlmbcnbgdempcd"),
        Vector(
            "ascii_long",
            "this_string_is_longer_than_a_single_sha256_hash_digest".toByteArray(Charsets.US_ASCII),
            "jimneklojkjdibfkgiiophfhjhbdgcfi",
        ),
    )

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "odd hex length" }
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    fun run(): NativeIdDiagnostic {
        var javaMatches = 0
        var nativeMatches = 0
        var validChecks = 0
        var invalidChecks = 0
        val available = ExtensionIdNative.isAvailable
        for (vector in VECTORS) {
            val javaId = InstallSupport.deriveExtensionId(vector.input)
            if (javaId == vector.expected) ++javaMatches
            if (available) {
                if (ExtensionIdNative.deriveExtensionId(vector.input) == vector.expected) {
                    ++nativeMatches
                }
                if (ExtensionIdNative.isValidExtensionId(vector.expected) == true) {
                    ++validChecks
                }
            }
        }
        if (available && ExtensionIdNative.isValidExtensionId("q".repeat(32)) == false) {
            ++invalidChecks
        }
        return NativeIdDiagnostic(
            available = available,
            failureReason = ExtensionIdNative.failureReason,
            vectorCount = VECTORS.size,
            javaMatches = javaMatches,
            nativeMatches = nativeMatches,
            validChecks = validChecks,
            invalidChecks = invalidChecks,
        )
    }
}
