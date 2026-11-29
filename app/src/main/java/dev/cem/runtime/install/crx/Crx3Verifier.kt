package dev.cem.runtime.install.crx

import dev.cem.runtime.install.BoundedCountingInputStream
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallPaths
import dev.cem.runtime.install.InstallSupport
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec

/**
 * Bounded Kotlin/JCA adaptation of Chromium's CRX3 verification contract, not a native build
 * of `components/crx_file/crx_verifier.cc`. Pinned source: 52bdd21723d5db0c9ab11716d38feac74828cf84.
 */
internal object Crx3Verifier {
    const val STORE_PUBLISHER_SHA256 = "61f7f2a6bfcf74cd0bc1fe2497cc9b04254c658f79f2145392867ea8366367cf"
    private val context = "CRX3 SignedData\u0000".toByteArray(Charsets.US_ASCII)
    private const val MAX_HEADER = 256 * 1024
    private const val MAX_SIGNED_HEADER = 4 * 1024
    private const val MAX_PROOFS = 8

    class Verified internal constructor(
        val extensionId: String,
        val developerKeySha256: String,
        val publisherKeySha256: String?,
        val packageSha256: String,
    )

    /**
     * Spool to the registry owner's private staging directory. The same file descriptor supplies
     * the bytes to the consumer only after all proofs (and any upstream download digest) pass.
     * The input remains caller-owned; the payload stream must not escape the callback.
     */
    fun <T> withVerifiedPayload(
        input: InputStream,
        limits: InstallLimits,
        stagingDir: Path,
        expectedStoreId: String?,
        consume: (Verified, InputStream) -> T,
    ): T {
        val temporary = Files.createTempFile(stagingDir, "crx-", ".tmp")
        try {
            FileChannel.open(
                temporary, StandardOpenOption.READ, StandardOpenOption.WRITE,
                StandardOpenOption.DELETE_ON_CLOSE, LinkOption.NOFOLLOW_LINKS,
            ).use { channel ->
                val result = verify(input, limits, expectedStoreId, Channels.newOutputStream(channel))
                channel.position(0)
                return BufferedInputStream(Channels.newInputStream(channel)).use { payload ->
                    payload.mark(4)
                    if (!payload.exact(4).contentEquals(byteArrayOf(80, 75, 3, 4))) throw invalid()
                    payload.reset()
                    consume(result, payload)
                }
            }
        } finally {
            // Also remove the empty file if the channel could not be opened.
            Files.deleteIfExists(temporary)
        }
    }

    private fun verify(input: InputStream, limits: InstallLimits, expectedStoreId: String?, payload: OutputStream): Verified {
        expectedStoreId?.let(InstallPaths::requireExtensionId)
        val digest = MessageDigest.getInstance("SHA-256")
        val stream = DigestInputStream(BoundedCountingInputStream(input, limits.maxArchiveBytes, "CRX3"), digest)
        if (!stream.exact(8).contentEquals(byteArrayOf(67, 114, 50, 52, 3, 0, 0, 0))) throw invalid()
        val size = stream.exact(4).let { bytes ->
            bytes.indices.fold(0L) { value, i -> value or ((bytes[i].toLong() and 255) shl (8 * i)) }
        }
        if (size !in 1..MAX_HEADER.toLong()) throw invalid()
        val header = stream.exact(size.toInt())
        for (i in 0..header.size - 4) {
            // Chromium rejects EOCD, ZIP64 end and ZIP64 locator tokens in the unsigned header.
            if (header[i] == 80.toByte() && header[i + 1] == 75.toByte() &&
                ((header[i + 2] == 5.toByte() && header[i + 3] == 6.toByte()) ||
                    (header[i + 2] == 6.toByte() && header[i + 3] in 6..7))
            ) throw invalid()
        }
        var signed: ByteArray? = null
        val proofs = mutableListOf<Pair<Int, ByteArray>>()
        Proto(header).each { field, wire ->
            when (field) {
                2, 3 -> {
                    if (proofs.size >= MAX_PROOFS) throw invalid()
                    proofs += field to bytes(wire, 8192 + limits.maxKeyBytes.coerceAtMost(4096))
                }
                10000 -> {
                    if (signed != null) throw invalid()
                    signed = bytes(wire, MAX_SIGNED_HEADER)
                }
                else -> skip(wire)
            }
        }
        val signedData = signed ?: throw invalid()
        var idBytes: ByteArray? = null
        Proto(signedData).each { field, wire ->
            if (field == 1) {
                if (idBytes != null) throw invalid()
                idBytes = bytes(wire, 16)
            } else skip(wire)
        }
        val rawId = idBytes?.takeIf { it.size == 16 } ?: throw invalid()
        val id = buildString(32) {
            for (byte in rawId) {
                append('a' + ((byte.toInt() and 255) ushr 4))
                append('a' + (byte.toInt() and 15))
            }
        }
        if (expectedStoreId != null && expectedStoreId != id) throw badProof()
        val len = ByteArray(4) { (signedData.size ushr (8 * it)).toByte() }
        var developer: String? = null
        var publisher = false
        try {
            val signatures = proofs.map { (kind, proof) ->
                var der: ByteArray? = null
                var signature: ByteArray? = null
                Proto(proof).each { field, wire ->
                    when (field) {
                        1 -> { if (der != null) throw invalid(); der = bytes(wire, minOf(4096, limits.maxKeyBytes)) }
                        2 -> { if (signature != null) throw invalid(); signature = bytes(wire, 4096) }
                        else -> skip(wire)
                    }
                }
                val rawKey = der?.takeIf { it.isNotEmpty() } ?: throw badProof()
                val rawSig = signature?.takeIf { it.isNotEmpty() } ?: throw badProof()
                val rsa = kind == 2
                val key = KeyFactory.getInstance(if (rsa) "RSA" else "EC").generatePublic(X509EncodedKeySpec(rawKey))
                if (!key.encoded.contentEquals(rawKey) || (key is RSAPublicKey && key.modulus.bitLength() !in 1024..8192)) {
                    throw badProof()
                }
                val fingerprint = InstallSupport.fingerprint(rawKey) ?: throw badProof()
                if (InstallSupport.deriveExtensionId(rawKey) == id) {
                    if (developer != null && developer != fingerprint) throw badProof()
                    developer = fingerprint
                }
                if (!rsa && fingerprint == STORE_PUBLISHER_SHA256) publisher = true
                val verifier = Signature.getInstance(if (rsa) "SHA256withRSA" else "SHA256withECDSA")
                verifier.initVerify(key)
                verifier.update(context)
                verifier.update(len)
                verifier.update(signedData)
                verifier to rawSig
            }
            val developerKey = developer ?: throw badProof()
            if (expectedStoreId != null && !publisher) throw badProof()
            val buffer = ByteArray(8192)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                val count = stream.read(buffer)
                if (count < 0) break
                if (count == 0) throw invalid()
                for ((verifier, _) in signatures) verifier.update(buffer, 0, count)
                payload.write(buffer, 0, count)
            }
            if (signatures.any { (verifier, signature) -> !verifier.verify(signature) }) throw badProof()
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            return Verified(id, developerKey, STORE_PUBLISHER_SHA256.takeIf { expectedStoreId != null && publisher }, hash)
        } catch (error: GeneralSecurityException) {
            throw badProof(error)
        }
    }

    private fun InputStream.exact(size: Int): ByteArray {
        val target = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = read(target, offset, size - offset)
            if (n <= 0) throw invalid()
            offset += n
        }
        return target
    }

    /** Strict bounded wire reader; groups are rejected, unknown scalar fields skipped. */
    private class Proto(private val data: ByteArray) {
        private var offset = 0
        fun each(visit: Proto.(Int, Int) -> Unit) {
            while (offset < data.size) {
                val tag = varint()
                if (tag !in 8..0xffffffffL) throw invalid()
                visit((tag ushr 3).toInt(), (tag and 7).toInt())
            }
        }
        private fun varint(): Long {
            var result = 0L
            for (i in 0..9) {
                if (offset >= data.size) throw invalid()
                val value = data[offset++].toInt() and 255
                if (i == 9 && value > 1) throw invalid()
                result = result or ((value.toLong() and 127) shl (i * 7))
                if (value < 128) return result
            }
            throw invalid()
        }
        private fun span(count: Long): Int {
            if (count !in 0..(data.size - offset).toLong()) throw invalid()
            offset += count.toInt()
            return offset
        }
        fun bytes(wire: Int, max: Int): ByteArray {
            if (wire != 2) throw invalid()
            val length = varint()
            if (length !in 0..max.toLong()) throw invalid()
            val start = offset
            return data.copyOfRange(start, span(length))
        }
        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> span(8)
                2 -> span(varint())
                5 -> span(4)
                else -> throw invalid()
            }
        }
    }

    private fun invalid() = InstallException(InstallFailure.INVALID_CRX, "invalid CRX3 container")
    private fun badProof(cause: Throwable? = null) =
        InstallException(InstallFailure.CRX_SIGNATURE_REJECTED, "CRX3 signature or release identity rejected", cause)
}
