package dev.cem.runtime.install

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.CRC32
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import dev.cem.runtime.manifest.ExtensionManifest
import dev.cem.runtime.manifest.InstallContentScript
import dev.cem.runtime.manifest.InstallManifestParseResult
import dev.cem.runtime.manifest.InstallManifestParser
import dev.cem.runtime.manifest.InstallableManifest
import dev.cem.runtime.manifest.ManifestParseResult
import dev.cem.runtime.manifest.ManifestParser

/** Shared validation and bounded-I/O helpers for the offline installer. */
internal object InstallSupport {
    /** Grants accepted by the current manifest projection and persisted state format. */
    val SUPPORTED_PERMISSIONS: Set<String> get() = InstallManifestParser.EXECUTABLE_PERMISSIONS

    private val MANIFEST_JSON = Json {
        isLenient = false
        allowComments = false
        allowTrailingComma = false
        allowSpecialFloatingPointValues = false
    }

    private val SECURE_RANDOM = SecureRandom()

    private val PUBLIC_KEY_ALGORITHMS = listOf("RSA", "EC")

    internal data class ParsedManifest(
        /** The executable subset handed to the scheduler and permission checks. */
        val manifest: ExtensionManifest,
        /** The validated raw manifest tree retained for `getManifest`. */
        val manifestJson: JsonObject,
        /** Full install-time compatibility view, including unsupported declarations. */
        val installable: InstallableManifest,
    )

    /**
     * Parses a manifest snapshot with the installation-compatible MV3 view.
     *
     * Installation accepts structurally valid packages even when they declare
     * features CEM cannot execute. Only [InstallableManifest.runtimeManifest] is
     * exposed to the scheduler and to storage-only permission grants, so a
     * declaration never expands real authority. The raw, validated tree is kept
     * for consent/diagnostics and for `getManifest`.
     *
     * [allowLegacyFallback] must be true **only** when reopening a snapshot
     * written by the Phase 1/2 in-memory format or an old state schema. Such
     * snapshots were only written after the strict execution parser accepted
     * them, so the fallback keeps existing installations loadable. New imports
     * always pass false: the installation validator's rejection is final and
     * cannot be bypassed through the old parser.
     */
    fun parseManifest(
        bytes: ByteArray,
        limits: InstallLimits,
        allowLegacyFallback: Boolean = false,
    ): ParsedManifest {
        if (bytes.size > limits.maxManifestBytes) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "manifest.json is ${bytes.size} bytes; limit is ${limits.maxManifestBytes}",
            )
        }
        val text = decodeUtf8(bytes, InstallFailure.MANIFEST_REJECTED, "manifest.json")
        when (val result = ManifestParser.parseForInstallation(text)) {
            is InstallManifestParseResult.Accepted -> {
                val installable = result.manifest
                return ParsedManifest(
                    installable.runtimeManifest,
                    installable.rawManifest,
                    installable,
                )
            }
            is InstallManifestParseResult.Rejected -> {
                if (allowLegacyFallback) {
                    val strict = ManifestParser.parse(text)
                    if (strict is ManifestParseResult.Accepted) {
                        val raw = parseRawJson(text)
                        return ParsedManifest(
                            strict.manifest,
                            raw,
                            compatibilityForStrict(strict.manifest, raw),
                        )
                    }
                }
                throw InstallException(
                    InstallFailure.MANIFEST_REJECTED,
                    "manifest.json was rejected by the MV3 installation validator",
                    manifestIssues = result.issues,
                )
            }
        }
    }

    private fun parseRawJson(text: String): JsonObject = try {
        MANIFEST_JSON.parseToJsonElement(text) as? JsonObject
            ?: throw InstallException(
                InstallFailure.MANIFEST_REJECTED,
                "manifest.json root must be a JSON object",
            )
    } catch (exception: SerializationException) {
        throw InstallException(
            InstallFailure.MANIFEST_REJECTED,
            "manifest.json is not valid JSON",
            exception,
        )
    } catch (exception: IllegalArgumentException) {
        throw InstallException(
            InstallFailure.MANIFEST_REJECTED,
            "manifest.json is not valid JSON",
            exception,
        )
    }

    /**
     * Compatibility view for a manifest accepted by the legacy strict parser.
     * Used only as a forward-compatibility fallback for stored snapshots.
     */
    private fun compatibilityForStrict(
        manifest: ExtensionManifest,
        raw: JsonObject,
    ): InstallableManifest = InstallableManifest(
        manifestVersion = manifest.manifestVersion,
        name = manifest.name,
        version = manifest.version,
        permissions = manifest.permissions.sorted(),
        optionalPermissions = emptyList(),
        hostPermissions = emptyList(),
        optionalHostPermissions = emptyList(),
        declaredContentScripts = manifest.contentScripts.mapIndexed { index, script ->
            InstallContentScript(
                index = index,
                path = "$.content_scripts[$index]",
                executable = script,
                unsupported = emptyList(),
            )
        },
        runtimeManifest = manifest,
        key = manifest.key,
        icons = manifest.icons,
        rawManifest = raw,
        unsupported = emptyList(),
        hasUnknownTopLevelDeclarations = false,
    )

    /**
     * Validates and returns the request/grant intersection. A grant may only name
     * a permission the manifest declares, and only permissions implemented by the
     * Phase 1 runtime.
     */
    fun validatePermissions(requested: Set<String>, granted: Set<String>): Set<String> {
        for (permission in requested) {
            requireSupportedPermission(permission)
        }
        for (permission in granted) {
            requireSupportedPermission(permission)
            if (permission !in requested) {
                throw InstallException(
                    InstallFailure.UNGRANTED_PERMISSION,
                    "permission '$permission' is not declared by the manifest",
                )
            }
        }
        return java.util.Collections.unmodifiableSet(granted.toSortedSet())
    }

    private fun requireSupportedPermission(permission: String) {
        if (permission !in SUPPORTED_PERMISSIONS) {
            throw InstallException(
                InstallFailure.UNSUPPORTED_PERMISSION,
                "permission '$permission' is not supported by the Phase 1 runtime",
            )
        }
    }

    /**
     * Decodes the manifest `key` and proves that it is a canonical
     * SubjectPublicKeyInfo DER encoding of an RSA or EC public key.
     *
     * The returned bytes are the DER input; the same bytes are used for the
     * extension id and for the release-identity fingerprint.
     */
    fun validateKey(key: String?, limits: InstallLimits): ByteArray? {
        if (key == null) return null
        if (key.isEmpty() || key.length > limits.maxKeyChars) {
            throw InstallException(InstallFailure.INVALID_KEY, "manifest key length is invalid")
        }
        val der = try {
            Base64.getDecoder().decode(key)
        } catch (exception: IllegalArgumentException) {
            throw InstallException(InstallFailure.INVALID_KEY, "manifest key is not Base64", exception)
        }
        if (der.isEmpty() || der.size > limits.maxKeyBytes) {
            throw InstallException(InstallFailure.INVALID_KEY, "manifest key DER length is invalid")
        }
        val canonical = try {
            val spec = X509EncodedKeySpec(der)
            PUBLIC_KEY_ALGORITHMS.any { algorithm ->
                try {
                    KeyFactory.getInstance(algorithm).generatePublic(spec).encoded.contentEquals(der)
                } catch (_: GeneralSecurityException) {
                    false
                }
            }
        } catch (_: GeneralSecurityException) {
            false
        }
        if (!canonical) {
            throw InstallException(
                InstallFailure.INVALID_KEY,
                "manifest key is not a supported DER public key",
            )
        }
        return der
    }

    /** Chrome-compatible local id: first 16 SHA-256 bytes, each nibble mapped to a..p. */
    fun deriveExtensionId(der: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(der)
        val builder = StringBuilder(32)
        for (index in 0 until 16) {
            val value = digest[index].toInt() and 0xFF
            builder.append('a' + (value ushr 4))
            builder.append('a' + (value and 0x0F))
        }
        return builder.toString()
    }

    fun fingerprint(der: ByteArray?): String? {
        if (der == null) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(der)
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            builder.append(HEX[value ushr 4])
            builder.append(HEX[value and 0x0F])
        }
        return builder.toString()
    }

    fun randomExtensionId(): String {
        val bytes = ByteArray(16)
        SECURE_RANDOM.nextBytes(bytes)
        val builder = StringBuilder(32)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            builder.append('a' + (value ushr 4))
            builder.append('a' + (value and 0x0F))
        }
        return builder.toString()
    }

    fun randomInstallationId(): String {
        val bytes = ByteArray(16)
        SECURE_RANDOM.nextBytes(bytes)
        val builder = StringBuilder(32)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            builder.append(HEX[value ushr 4])
            builder.append(HEX[value and 0x0F])
        }
        return builder.toString()
    }

    fun randomToken(): String = randomInstallationId()

    fun crc32(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): Long =
        CRC32().apply { update(bytes, offset, length) }.value

    fun decodeUtf8(bytes: ByteArray, failure: InstallFailure, what: String): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (exception: CharacterCodingException) {
        throw InstallException(failure, "$what is not valid UTF-8", exception)
    }

    private val HEX = "0123456789abcdef".toCharArray()
}

/**
 * Wraps a caller-owned stream so that closing the ZIP reader never closes the
 * caller's stream.
 */
internal class NonClosingInputStream(
    private val delegate: InputStream,
) : InputStream() {
    override fun read(): Int = delegate.read()

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        delegate.read(buffer, offset, length)

    override fun available(): Int = delegate.available()

    override fun close() = Unit
}

/**
 * Counts every byte read and fails as soon as a fixed budget is exceeded. This
 * bounds both compressed input and read-ahead before any larger allocation.
 */
internal class BoundedCountingInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
    private val what: String,
) : InputStream() {
    var bytesRead: Long = 0L
        private set

    override fun read(): Int {
        val value = delegate.read()
        if (value >= 0) {
            bytesRead += 1
            checkLimit()
        }
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = delegate.read(buffer, offset, length)
        if (read > 0) {
            bytesRead += read
            checkLimit()
        }
        return read
    }

    override fun available(): Int = delegate.available()

    override fun close() = delegate.close()

    private fun checkLimit() {
        if (bytesRead > maxBytes) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "$what exceeds the $maxBytes byte limit",
            )
        }
    }
}
