package dev.cem.runtime.manifest

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/** I/O or authorization failure while reading an unpacked extension. */
class UnpackedExtensionException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Reads `manifest.json` from an unpacked extension directory.
 *
 * Only a directory rooted at an explicitly supplied, canonical [authorizedRoot]
 * is accepted. Every component below that root is checked with NOFOLLOW_LINKS
 * and symbolic links are rejected. The file must be a regular file, is read
 * with a byte limit, and is decoded as strict UTF-8 before parsing. The parser
 * applies its own character, depth and collection limits.
 *
 * This class does not install, copy or execute the extension. Path checks are
 * best-effort against a concurrent attacker on platforms without an atomic
 * `openat`/NOFOLLOW equivalent; callers should keep the authorized root under
 * their own control and not point it at a shared or user-writable tree.
 */
class UnpackedManifestReader(
    authorizedRoot: Path,
    private val limits: ManifestLimits = ManifestLimits.DEFAULT,
    private val maxManifestBytes: Long = DEFAULT_MAX_MANIFEST_BYTES,
    private val maxPathComponents: Int = DEFAULT_MAX_PATH_COMPONENTS,
) {
    private val root: Path = canonicalAuthorizedRoot(authorizedRoot)

    init {
        require(maxManifestBytes > 0) { "maxManifestBytes must be positive" }
        require(maxPathComponents > 0) { "maxPathComponents must be positive" }
    }

    fun read(extensionDirectory: Path): ManifestParseResult {
        val directory = requireAuthorizedDirectory(extensionDirectory)
        val manifest = directory.resolve(MANIFEST_FILE)

        if (Files.isSymbolicLink(manifest)) {
            throw UnpackedExtensionException("$MANIFEST_FILE must not be a symbolic link")
        }
        val attributes = try {
            Files.readAttributes(
                manifest,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (exception: IOException) {
            throw UnpackedExtensionException("cannot read $MANIFEST_FILE attributes", exception)
        }
        if (!attributes.isRegularFile) {
            throw UnpackedExtensionException("$MANIFEST_FILE must be a regular file")
        }
        if (attributes.size() > maxManifestBytes) {
            throw UnpackedExtensionException(
                "$MANIFEST_FILE is ${attributes.size()} bytes; limit is $maxManifestBytes",
            )
        }

        val bytes = readLimited(manifest)
        val text = decodeUtf8(bytes)
        return ManifestParser.parse(text, limits)
    }

    private fun readLimited(path: Path): ByteArray {
        val stream = try {
            Files.newInputStream(
                path,
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (exception: IOException) {
            throw UnpackedExtensionException("cannot open $MANIFEST_FILE", exception)
        } catch (exception: UnsupportedOperationException) {
            throw UnpackedExtensionException(
                "this filesystem does not support no-follow reads",
                exception,
            )
        }

        stream.use { input ->
            val output = ByteArrayOutputStream(minOf(maxManifestBytes, 8_192L).toInt())
            val buffer = ByteArray(8_192)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxManifestBytes) {
                    throw UnpackedExtensionException(
                        "$MANIFEST_FILE exceeds the $maxManifestBytes byte limit",
                    )
                }
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }

    private fun decodeUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (exception: CharacterCodingException) {
        throw UnpackedExtensionException("$MANIFEST_FILE is not valid UTF-8", exception)
    }

    private fun requireAuthorizedDirectory(requested: Path): Path {
        if (!requested.isAbsolute) {
            throw UnpackedExtensionException("extension directory must be absolute")
        }

        val normalized = requested.toAbsolutePath().normalize()
        if (!normalized.startsWith(root)) {
            throw UnpackedExtensionException("extension directory is outside the authorized root")
        }

        var current = root
        var depth = 0
        for (segment in root.relativize(normalized)) {
            depth += 1
            if (depth > maxPathComponents) {
                throw UnpackedExtensionException(
                    "extension directory exceeds $maxPathComponents path components",
                )
            }
            current = current.resolve(segment)
            if (Files.isSymbolicLink(current)) {
                throw UnpackedExtensionException(
                    "symbolic links are not allowed below the authorized root",
                )
            }
        }

        if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw UnpackedExtensionException("extension path must be a directory")
        }
        return normalized
    }

    private fun canonicalAuthorizedRoot(path: Path): Path {
        val absolute = path.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(absolute)) {
            throw UnpackedExtensionException("authorized root must not be a symbolic link")
        }
        val real = try {
            absolute.toRealPath()
        } catch (exception: IOException) {
            throw UnpackedExtensionException("authorized root does not exist", exception)
        }
        if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
            throw UnpackedExtensionException("authorized root must be a directory")
        }
        return real
    }

    companion object {
        const val MANIFEST_FILE: String = "manifest.json"
        const val DEFAULT_MAX_MANIFEST_BYTES: Long = 524_288L
        const val DEFAULT_MAX_PATH_COMPONENTS: Int = 32
    }
}
