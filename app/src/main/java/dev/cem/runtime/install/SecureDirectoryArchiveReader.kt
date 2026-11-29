package dev.cem.runtime.install

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission

/**
 * Reads an unpacked extension directory without following symbolic links and
 * without resolving names through path strings.
 *
 * A plain `DirectoryStream` cannot protect against a concurrent actor replacing
 * a directory after it has been inspected. Therefore unpacked installs fail
 * closed unless the active filesystem actually provides
 * [SecureDirectoryStream]. The source directory must also be a private staging
 * directory: on filesystems with POSIX attributes, group/other write access is
 * rejected.
 *
 * This is still not a general-purpose sandbox. The caller must keep the staging
 * directory under a single owner and must not let an untrusted process write to
 * it concurrently. A concurrent writer can still change file contents between
 * the attribute check and the read; every read is bounded and the resulting
 * snapshot is immutable, but the caller should treat such a race as a breach of
 * the staging contract rather than an isolation guarantee.
 */
internal object SecureDirectoryArchiveReader {
    fun read(source: Path, limits: InstallLimits): Map<String, ByteArray> {
        val directory = source.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(directory)) {
            throw InstallException(
                InstallFailure.UNSUPPORTED_SOURCE,
                "unpacked source must not be a symbolic link",
            )
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw InstallException(
                InstallFailure.NOT_FOUND,
                "unpacked source must be an existing directory",
            )
        }
        requirePrivateDirectory(directory)

        val stream = try {
            Files.newDirectoryStream(directory)
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot open unpacked source directory",
                exception,
            )
        }
        if (stream !is SecureDirectoryStream<*>) {
            runCatching { stream.close() }
            throw InstallException(
                InstallFailure.UNSUPPORTED_SOURCE,
                "filesystem does not provide SecureDirectoryStream; refusing racy unpacked install",
            )
        }
        @Suppress("UNCHECKED_CAST")
        val secure = stream as SecureDirectoryStream<Path>

        val builder = FileSetBuilder(limits)
        try {
            secure.use { walk(it, "", 0, builder, limits) }
        } catch (exception: InstallException) {
            throw exception
        } catch (exception: UnsupportedOperationException) {
            throw InstallException(
                InstallFailure.UNSUPPORTED_SOURCE,
                "filesystem does not support race-free directory reads",
                exception,
            )
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot read unpacked source directory",
                exception,
            )
        }

        if (!builder.contains("manifest.json")) {
            throw InstallException(
                InstallFailure.MISSING_MANIFEST,
                "unpacked source does not contain manifest.json at its root",
            )
        }
        return builder.build()
    }

    private fun walk(
        directory: SecureDirectoryStream<Path>,
        prefix: String,
        depth: Int,
        builder: FileSetBuilder,
        limits: InstallLimits,
    ) {
        if (depth > limits.maxDirectoryDepth) {
            throw InstallException(
                InstallFailure.LIMIT_EXCEEDED,
                "unpacked source exceeds ${limits.maxDirectoryDepth} directory levels",
            )
        }
        for (entry in directory) {
            val namePath = entry.fileName ?: throw InstallException(
                InstallFailure.INVALID_PATH,
                "filesystem entry has no name",
            )
            val name = InstallPaths.requireFileName(namePath.toString(), limits)
            val relative = InstallPaths.normalizeFilePath(
                if (prefix.isEmpty()) name else "$prefix/$name",
                limits,
            )
            val attributes = readAttributes(directory, namePath, relative)
            when {
                attributes.isSymbolicLink -> throw InstallException(
                    InstallFailure.INVALID_PATH,
                    "symbolic links are not allowed in an unpacked source",
                )
                attributes.isDirectory -> {
                    requirePrivateDirectory(directory, namePath)
                    builder.addDirectory(relative)
                    val child = try {
                        directory.newDirectoryStream(namePath, LinkOption.NOFOLLOW_LINKS)
                    } catch (exception: IOException) {
                        throw InstallException(
                            InstallFailure.INVALID_PATH,
                            "unpacked source contains an unreadable directory",
                            exception,
                        )
                    }
                    if (child !is SecureDirectoryStream<*>) {
                        runCatching { child.close() }
                        throw InstallException(
                            InstallFailure.UNSUPPORTED_SOURCE,
                            "filesystem stopped providing SecureDirectoryStream below the source root",
                        )
                    }
                    @Suppress("UNCHECKED_CAST")
                    val secureChild = child as SecureDirectoryStream<Path>
                    secureChild.use { walk(it, relative, depth + 1, builder, limits) }
                }
                attributes.isRegularFile -> {
                    if (relative == "manifest.json") {
                        if (attributes.size() > limits.maxManifestBytes) {
                            throw InstallException(
                                InstallFailure.LIMIT_EXCEEDED,
                                "manifest.json exceeds the ${limits.maxManifestBytes} byte limit",
                            )
                        }
                    } else if (attributes.size() > limits.maxEntryBytes) {
                        throw InstallException(
                            InstallFailure.LIMIT_EXCEEDED,
                            "unpacked file '$relative' exceeds the ${limits.maxEntryBytes} byte limit",
                        )
                    }
                    val bytes = readFile(directory, namePath, limits)
                    builder.addFile(relative, bytes)
                }
                else -> throw InstallException(
                    InstallFailure.INVALID_PATH,
                    "unpacked source contains a non-regular entry",
                )
            }
        }
    }

    private fun readAttributes(
        directory: SecureDirectoryStream<Path>,
        name: Path,
        relative: String,
    ): BasicFileAttributes {
        val view = directory.getFileAttributeView(
            name,
            BasicFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS,
        ) ?: throw InstallException(
            InstallFailure.UNSUPPORTED_SOURCE,
            "filesystem does not provide no-follow attributes",
        )
        return try {
            view.readAttributes()
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot read attributes for unpacked entry '$relative'",
                exception,
            )
        }
    }

    private fun readFile(
        directory: SecureDirectoryStream<Path>,
        name: Path,
        limits: InstallLimits,
    ): ByteArray {
        val options: Set<OpenOption> = setOf(
            StandardOpenOption.READ,
            LinkOption.NOFOLLOW_LINKS,
        )
        val channel: SeekableByteChannel = try {
            directory.newByteChannel(name, options)
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.INVALID_PATH,
                "unpacked source contains an unreadable file",
                exception,
            )
        }
        channel.use {
            val input = Channels.newInputStream(it)
            val output = ByteArrayOutputStream(minOf(limits.maxEntryBytes, 8_192L).toInt())
            val buffer = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > limits.maxEntryBytes) {
                    throw InstallException(
                        InstallFailure.LIMIT_EXCEEDED,
                        "unpacked file exceeds the ${limits.maxEntryBytes} byte limit",
                    )
                }
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }

    private fun requirePrivateDirectory(path: Path) {
        val view = try {
            Files.getFileAttributeView(
                path,
                PosixFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (_: UnsupportedOperationException) {
            return
        }
        val permissions = try {
            view?.readAttributes()?.permissions() ?: return
        } catch (_: UnsupportedOperationException) {
            return
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot read unpacked source permissions",
                exception,
            )
        }
        rejectSharedWrite(permissions)
    }

    private fun requirePrivateDirectory(
        directory: SecureDirectoryStream<Path>,
        name: Path,
    ) {
        val view = try {
            directory.getFileAttributeView(
                name,
                PosixFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (_: UnsupportedOperationException) {
            return
        }
        val permissions = try {
            view?.readAttributes()?.permissions() ?: return
        } catch (_: UnsupportedOperationException) {
            return
        } catch (exception: IOException) {
            throw InstallException(
                InstallFailure.IO,
                "cannot read unpacked directory permissions",
                exception,
            )
        }
        rejectSharedWrite(permissions)
    }

    private fun rejectSharedWrite(permissions: Set<PosixFilePermission>) {
        if (PosixFilePermission.GROUP_WRITE in permissions ||
            PosixFilePermission.OTHERS_WRITE in permissions
        ) {
            throw InstallException(
                InstallFailure.UNSUPPORTED_SOURCE,
                "unpacked source must be a private staging directory (group/other write is not allowed)",
            )
        }
    }
}
