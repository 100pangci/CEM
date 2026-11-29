package dev.cem.manager

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import dev.cem.runtime.install.InstallLimits
import dev.cem.runtime.install.InstallPaths
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** SAF identifiers stay opaque. A document's name is only ever used as a logical ZIP key. */
internal class SafStaging(private val resolver: ContentResolver, private val limits: InstallLimits) {
    fun stage(uri: Uri, directory: Boolean, output: OutputStream, checkCancelled: () -> Unit) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty()) {
            throw InstallException(InstallFailure.UNSUPPORTED_SOURCE, "SAF requires a content URI")
        }
        if (!directory) {
            resolver.openInputStream(uri).orUnreadable().use { input ->
                copyBounded(input, output, limits.maxArchiveBytes, checkCancelled)
            }
            return
        }
        if (!DocumentsContract.isTreeUri(uri)) {
            throw InstallException(InstallFailure.UNSUPPORTED_SOURCE, "SAF directory requires a tree URI")
        }
        val root = DocumentsContract.getTreeDocumentId(uri)
        fun document(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(uri, id)
        val source = object : DocumentTree {
            override fun children(parent: String, visit: (DocumentEntry) -> Unit) {
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, parent)
                val columns = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_FLAGS,
                )
                // Read one bounded directory at a time. Recursion happens only after its cursor closes.
                resolver.query(children, columns, null, null, null).orUnreadable().use { cursor ->
                    val id = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val name = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mime = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val flags = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_FLAGS)
                    while (cursor.moveToNext()) {
                        checkCancelled()
                        if (cursor.getInt(flags) and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT != 0) {
                            throw InstallException(InstallFailure.UNSUPPORTED_SOURCE, "virtual SAF documents are unsupported")
                        }
                        val type = cursor.getString(mime).orUnreadable()
                        visit(DocumentEntry(
                            cursor.getString(id).orUnreadable(), cursor.getString(name).orUnreadable(),
                            type == DocumentsContract.Document.MIME_TYPE_DIR,
                        ))
                    }
                }
            }

            override fun open(id: String): InputStream = resolver.openInputStream(document(id)).orUnreadable()
        }
        stageDocumentTree(source, root, output, limits, checkCancelled)
    }
}

internal data class DocumentEntry(val id: String, val name: String, val directory: Boolean)
internal interface DocumentTree {
    fun children(parent: String, visit: (DocumentEntry) -> Unit)
    fun open(id: String): InputStream
}

/** Adapt a SAF tree to the existing ZIP reader; never create filesystem paths from provider data. */
internal fun stageDocumentTree(
    source: DocumentTree,
    root: String,
    output: OutputStream,
    limits: InstallLimits,
    checkCancelled: () -> Unit = {},
) {
    val ids = hashSetOf(root)
    var total = 0L
    ZipOutputStream(output, Charsets.UTF_8).use { zip ->
        zip.setLevel(Deflater.NO_COMPRESSION)
        fun walk(parent: String, prefix: String, depth: Int) {
            val children = mutableListOf<Pair<DocumentEntry, String>>()
            val names = hashSetOf<String>()
            source.children(parent) { entry ->
                checkCancelled()
                if (ids.size > limits.maxEntries || entry.id.length !in 1..4096) throw limitError()
                if (!ids.add(entry.id)) {
                    throw InstallException(InstallFailure.PATH_CONFLICT, "SAF document tree contains an alias or cycle")
                }
                InstallPaths.requireFileName(entry.name, limits)
                val path = prefix + entry.name + if (entry.directory) "/" else ""
                InstallPaths.normalizeArchivePath(path, entry.directory, limits)
                if (!names.add(entry.name)) {
                    throw InstallException(InstallFailure.DUPLICATE_PATH, "SAF directory has ambiguous names")
                }
                children += entry to path
            }
            for ((entry, path) in children) {
                checkCancelled()
                if (entry.directory && depth >= limits.maxDirectoryDepth) throw limitError()
                zip.putNextEntry(ZipEntry(path))
                if (!entry.directory) {
                    source.open(entry.id).use {
                        total += copyBounded(it, zip, minOf(limits.maxEntryBytes, limits.maxTotalBytes - total), checkCancelled)
                    }
                }
                zip.closeEntry()
                if (entry.directory) walk(entry.id, path, depth + 1)
            }
        }
        if (root.length !in 1..4096) throw limitError()
        walk(root, "", 0)
    }
}

private fun copyBounded(input: InputStream, output: OutputStream, max: Long, checkCancelled: () -> Unit): Long {
    val buffer = ByteArray(8192)
    var copied = 0L
    while (true) {
        checkCancelled()
        val read = input.read(buffer)
        if (read < 0) return copied
        if (read == 0) throw InstallException(InstallFailure.IO, "SAF stream did not make progress")
        copied += read
        if (copied > max) throw limitError()
        output.write(buffer, 0, read)
    }
}

private fun limitError() = InstallException(InstallFailure.LIMIT_EXCEEDED, "SAF source exceeds import bounds")
private fun <T : Any> T?.orUnreadable(): T = this ?: throw InstallException(InstallFailure.IO, "SAF document is unavailable")
