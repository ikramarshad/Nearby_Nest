package io.github.ikramarshad.nearbynest.app.platform

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import io.github.ikramarshad.nearbynest.core.transfer.FileSendItem
import io.github.ikramarshad.nearbynest.core.transfer.PathRules
import io.github.ikramarshad.nearbynest.core.transfer.RandomReader
import io.github.ikramarshad.nearbynest.core.transfer.SendItem
import java.io.File
import java.io.IOException

/** A file chosen with the system picker or shared from another app, read with positional reads. */
class UriSendItem(
    private val context: Context,
    private val uri: Uri,
    override val path: String,
    override val size: Long,
    override val mtime: Long,
) : SendItem {
    override fun open(): RandomReader {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("can't open $path")
        return object : RandomReader {
            override fun read(position: Long, buf: ByteArray, off: Int, len: Int): Int {
                val n = Os.pread(pfd.fileDescriptor, buf, off, len, position)
                return if (n == 0 && len > 0) -1 else n
            }
            override fun close() = pfd.close()
        }
    }
}

object SendItems {
    class Result(val items: List<SendItem>, val skipped: Int)

    /** Files from the picker or a share. Streams that can't seek (rare) are copied to the cache first. */
    fun fromUris(context: Context, uris: List<Uri>): Result {
        val items = ArrayList<SendItem>()
        val used = HashSet<String>()
        var skipped = 0
        for (uri in uris) {
            try {
                val (rawName, size, mtime) = describe(context, uri)
                val name = PathRules.unique(clean(rawName)) { it.lowercase() in used }
                used += name.lowercase()
                items += seekable(context, uri, name, size, mtime)
            } catch (e: Exception) {
                skipped++
            }
        }
        return Result(items, skipped)
    }

    /** All files in a folder picked with OPEN_DOCUMENT_TREE, keeping the structure under the folder's name. */
    fun fromTree(context: Context, tree: Uri): Result {
        val resolver = context.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val rootName = resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, rootId),
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Folder"
        val items = ArrayList<SendItem>()
        var skipped = 0
        fun walk(docId: String, prefix: String) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            val rows = ArrayList<Array<Any?>>()
            resolver.query(children, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) rows += arrayOf(c.getString(0), c.getString(1), c.getString(2),
                    if (c.isNull(3)) -1L else c.getLong(3), if (c.isNull(4)) 0L else c.getLong(4))
            }
            rows.sortBy { (it[1] as String?)?.lowercase() }
            for (r in rows) {
                val id = r[0] as String
                val name = clean(r[1] as String? ?: continue)
                if (r[2] == DocumentsContract.Document.MIME_TYPE_DIR) walk(id, "$prefix$name/")
                else {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    val size = (r[3] as Long).takeIf { it >= 0 } ?: runCatching { resolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: -1
                    if (size < 0) { skipped++; continue }
                    items += UriSendItem(context, uri, "$prefix$name", size, r[4] as Long)
                }
            }
        }
        walk(rootId, clean(rootName) + "/")
        return Result(items, skipped)
    }

    private fun clean(name: String) = PathRules.sanitize(name)?.lastOrNull() ?: "file"

    private fun describe(context: Context, uri: Uri): Triple<String, Long, Long> {
        var name: String? = null
        var size = -1L
        var mtime = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                    c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 && !c.isNull(it) }?.let { mtime = c.getLong(it) }
                }
            }
        }
        if (name == null && uri.scheme == "file") name = uri.lastPathSegment
        return Triple(name ?: "shared-file", size, mtime)
    }

    private fun seekable(context: Context, uri: Uri, name: String, size: Long, mtime: Long): SendItem {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("can't open")
        val stat = pfd.use { it.statSize }
        if (stat >= 0) return UriSendItem(context, uri, name, if (size >= 0) size else stat, mtime)
        // A pipe: copy it once so it can be read at any offset and resumed.
        val dir = File(context.cacheDir, "outgoing").apply { mkdirs() }
        val copy = File(dir, "${System.nanoTime()}-$name")
        context.contentResolver.openInputStream(uri)!!.use { input -> copy.outputStream().use { input.copyTo(it, 1 shl 20) } }
        return FileSendItem(name, copy.toPath())
    }
}
