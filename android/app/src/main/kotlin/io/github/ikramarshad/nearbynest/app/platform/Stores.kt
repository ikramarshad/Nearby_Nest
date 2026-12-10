package io.github.ikramarshad.nearbynest.app.platform

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.system.Os
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import io.github.ikramarshad.nearbynest.core.crypto.Hex
import io.github.ikramarshad.nearbynest.core.crypto.sha256
import io.github.ikramarshad.nearbynest.core.transfer.FileSystemStore
import io.github.ikramarshad.nearbynest.core.transfer.PartialFile
import io.github.ikramarshad.nearbynest.core.transfer.ReceiveStore
import io.github.ikramarshad.nearbynest.core.transfer.ResumeState
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

const val SAVE_FOLDER = "NearbyNest"

/** Where received files go: Downloads/NearbyNest, through MediaStore on Android 10+ and a plain folder before. */
object ReceiveStores {
    fun create(context: Context): ReceiveStore =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStoreReceiveStore(context) else LegacyReceiveStore(context)

    val displayFolder = "Download/$SAVE_FOLDER"
}

private fun key(vararg s: String) = Hex.encode(sha256(s.joinToString("|").toByteArray())).take(32)

private fun mimeOf(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"

/** Resume records in app-private storage, shared by both stores. */
private class ResumeFiles(dir: File) {
    private val dir = File(dir, "resume").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun file(peerId: String, transferId: String) = File(dir, key(peerId, transferId) + ".json")

    fun load(peerId: String, transferId: String): ResumeState? =
        runCatching { json.decodeFromString(ResumeState.serializer(), file(peerId, transferId).readText()) }.getOrNull()

    fun save(state: ResumeState) {
        val f = file(state.peerId, state.transferId)
        val tmp = File(f.path + ".tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(json.encodeToString(ResumeState.serializer(), state).toByteArray())
            out.fd.sync()
        }
        if (!tmp.renameTo(f)) throw IOException("could not save resume state")
    }

    fun delete(peerId: String, transferId: String) { file(peerId, transferId).delete() }

    /** Deletes records older than [maxAgeMs]; returns how many. */
    fun expire(maxAgeMs: Long): Int {
        val now = System.currentTimeMillis()
        return dir.listFiles()?.count { now - it.lastModified() > maxAgeMs && it.delete() } ?: 0
    }
}

/**
 * Android 10+: each incoming file is a pending MediaStore Downloads entry from the first byte, written in place
 * (positional writes, so parallel lanes and resume work), hidden from other apps until it is verified and committed.
 * MediaStore itself never overwrites: a taken name gets " (1)".
 */
@RequiresApi(Build.VERSION_CODES.Q)
class MediaStoreReceiveStore(private val context: Context) : ReceiveStore {
    private val resolver = context.contentResolver
    private val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val base = Environment.DIRECTORY_DOWNLOADS + "/" + SAVE_FOLDER + "/"
    private val partDir = File(context.filesDir, "partial").apply { mkdirs() }
    private val resume = ResumeFiles(context.filesDir)

    override fun freeBytes(): Long = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(Long.MAX_VALUE)

    override fun topLevelExists(name: String): Boolean {
        val like = base + name.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/%"
        val selection = "(${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?) OR " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'"
        val args = arrayOf(base, name, like)
        val found = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val q = Bundle().apply {
                    putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }
                resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), q, null)
            } else {
                @Suppress("DEPRECATION")
                resolver.query(MediaStore.setIncludePending(collection), arrayOf(MediaStore.MediaColumns._ID), selection, args, null)
            }?.use { it.count > 0 } ?: false
        }.getOrDefault(false)
        if (found) return true
        // Files other apps put there are invisible to MediaStore queries but may still be visible as files.
        val legacy = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "$SAVE_FOLDER/$name")
        return runCatching { legacy.exists() }.getOrDefault(false)
    }

    override fun openPartial(peerId: String, transferId: String, index: Int, segments: List<String>, size: Long): PartialFile {
        val mapFile = File(partDir, key(peerId, transferId, index.toString()) + ".uri")
        val existing = runCatching { Uri.parse(mapFile.readText()) }.getOrNull()?.takeIf { exists(it) }
        val uri = existing ?: run {
            val name = segments.last()
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, base + segments.dropLast(1).joinToString("") { "$it/" })
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val u = resolver.insert(collection, values) ?: throw IOException("permission_denied: could not create a file in Downloads")
            mapFile.writeText(u.toString())
            u
        }
        return MediaPartial(uri, mapFile)
    }

    private fun exists(uri: Uri): Boolean = runCatching {
        resolver.openFileDescriptor(uri, "r")?.use { true } ?: false
    }.getOrDefault(false)

    private inner class MediaPartial(private val uri: Uri, private val mapFile: File) : PartialFile {
        private var pfd: ParcelFileDescriptor? = null
        @Volatile private var dead = false

        @Synchronized private fun fd(): java.io.FileDescriptor {
            if (dead) throw IOException("file was finished or discarded")
            val p = pfd ?: (resolver.openFileDescriptor(uri, "rw") ?: throw IOException("could not open $uri")).also { pfd = it }
            return p.fileDescriptor
        }

        override fun write(position: Long, buf: ByteArray, off: Int, len: Int) {
            val fd = fd()
            var done = 0
            try {
                while (done < len) done += Os.pwrite(fd, buf, off + done, len - done, position + done)
            } catch (e: android.system.ErrnoException) {
                throw IOException(if (e.errno == android.system.OsConstants.ENOSPC) "No space left on device" else e.message, e)
            }
        }

        override fun read(position: Long, buf: ByteArray, off: Int, len: Int): Int {
            val n = Os.pread(fd(), buf, off, len, position)
            return if (n == 0 && len > 0) -1 else n
        }

        override fun sync() { Os.fsync(fd()) }

        override fun commit(): String {
            fd() // create the file even when it is empty
            close()
            dead = true
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, values, null, null) != 1) throw IOException("could not publish the file")
            mapFile.delete()
            return resolver.query(uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) + it.getString(1) else null
            } ?: uri.toString()
        }

        override fun discard() {
            dead = true
            close()
            runCatching { resolver.delete(uri, null, null) }
            mapFile.delete()
        }

        @Synchronized override fun close() { runCatching { pfd?.close() }; pfd = null }
    }

    override fun loadResume(peerId: String, transferId: String) = resume.load(peerId, transferId)
    override fun saveResume(state: ResumeState) = resume.save(state)
    override fun deleteResume(peerId: String, transferId: String) = resume.delete(peerId, transferId)

    /** Drops resume records and pending files older than a day. */
    fun cleanup() {
        resume.expire(24 * 3600_000L)
        val now = System.currentTimeMillis()
        partDir.listFiles()?.filter { now - it.lastModified() > 24 * 3600_000L }?.forEach { f ->
            runCatching { resolver.delete(Uri.parse(f.readText()), null, null) }
            f.delete()
        }
    }
}

/** Android 8 and 9: a plain folder in Downloads (needs WRITE_EXTERNAL_STORAGE), then a media scan. */
class LegacyReceiveStore(private val context: Context) : ReceiveStore {
    private val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SAVE_FOLDER)
    private val inner by lazy { root.mkdirs(); FileSystemStore(root.toPath()) }

    override fun freeBytes() = inner.freeBytes()
    override fun topLevelExists(name: String) = inner.topLevelExists(name)
    override fun openPartial(peerId: String, transferId: String, index: Int, segments: List<String>, size: Long): PartialFile {
        val p = inner.openPartial(peerId, transferId, index, segments, size)
        return object : PartialFile by p {
            override fun commit(): String = p.commit().also { MediaScannerConnection.scanFile(context, arrayOf(it), null, null) }
        }
    }
    override fun loadResume(peerId: String, transferId: String) = inner.loadResume(peerId, transferId)
    override fun saveResume(state: ResumeState) = inner.saveResume(state)
    override fun deleteResume(peerId: String, transferId: String) = inner.deleteResume(peerId, transferId)
}
