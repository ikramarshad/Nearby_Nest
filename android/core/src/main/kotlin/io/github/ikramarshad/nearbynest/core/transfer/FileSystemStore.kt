package io.github.ikramarshad.nearbynest.core.transfer

import io.github.ikramarshad.nearbynest.core.crypto.Hex
import io.github.ikramarshad.nearbynest.core.crypto.sha256
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

// Java 8 APIs only here: this also runs on Android 8 (API 26).
/**
 * Receive store on a plain folder (desktop JVM, tests, the interop CLI).
 * Partial files live in a hidden folder inside [root] so the final move is a rename on the same disk.
 */
class FileSystemStore(private val root: Path, private val stateDir: Path = root.resolve(".nearbynest")) : ReceiveStore {
    private val parts = stateDir.resolve("partial")
    private val resume = stateDir.resolve("resume")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    init {
        Files.createDirectories(parts)
        Files.createDirectories(resume)
    }

    override fun freeBytes(): Long = Files.getFileStore(root).usableSpace

    override fun topLevelExists(name: String): Boolean =
        name.equals(stateDir.fileName.toString(), ignoreCase = true) || Files.exists(root.resolve(name))

    private fun key(vararg s: String) = Hex.encode(sha256(s.joinToString("|").toByteArray())).take(32)

    override fun openPartial(peerId: String, transferId: String, index: Int, segments: List<String>, size: Long): PartialFile =
        FsPartial(parts.resolve(key(peerId, transferId, index.toString()) + ".part"), segments)

    private inner class FsPartial(private val path: Path, private val segments: List<String>) : PartialFile {
        private var channel: FileChannel? = null
        @Volatile private var dead = false

        @Synchronized private fun ch(): FileChannel = channel ?: if (dead) throw java.io.IOException("file was finished or discarded") else FileChannel.open(path,
            StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE).also { channel = it }

        override fun write(position: Long, buf: ByteArray, off: Int, len: Int) {
            val bb = ByteBuffer.wrap(buf, off, len)
            var p = position
            val c = ch()
            while (bb.hasRemaining()) p += c.write(bb, p)
        }

        override fun read(position: Long, buf: ByteArray, off: Int, len: Int): Int = ch().read(ByteBuffer.wrap(buf, off, len), position)

        override fun sync() { ch().force(true) }

        override fun commit(): String {
            ch() // make sure the file exists, also for empty files
            close()
            dead = true
            var dir = root
            for (s in segments.dropLast(1)) dir = dir.resolve(s)
            Files.createDirectories(dir)
            val name = segments.last()
            while (true) {
                val target = dir.resolve(PathRules.unique(name) { Files.exists(dir.resolve(it)) })
                try {
                    Files.move(path, target, StandardCopyOption.ATOMIC_MOVE)
                    if (Files.exists(path)) continue
                    return target.toString()
                } catch (e: FileAlreadyExistsException) {
                    continue
                } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(path, target)
                    return target.toString()
                }
            }
        }

        override fun discard() { dead = true; close(); Files.deleteIfExists(path) }

        @Synchronized override fun close() { channel?.close(); channel = null }
    }

    private fun resumeFile(peerId: String, transferId: String) = resume.resolve(key(peerId, transferId) + ".json")

    override fun loadResume(peerId: String, transferId: String): ResumeState? {
        val f = resumeFile(peerId, transferId)
        if (!Files.exists(f)) return null
        return runCatching { json.decodeFromString(ResumeState.serializer(), String(Files.readAllBytes(f), Charsets.UTF_8)) }.getOrNull()
    }

    override fun saveResume(state: ResumeState) {
        val f = resumeFile(state.peerId, state.transferId)
        val tmp = f.resolveSibling(f.fileName.toString() + ".tmp")
        Files.write(tmp, json.encodeToString(ResumeState.serializer(), state).toByteArray(Charsets.UTF_8))
        FileChannel.open(tmp, StandardOpenOption.WRITE).use { it.force(true) }
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    override fun deleteResume(peerId: String, transferId: String) {
        Files.deleteIfExists(resumeFile(peerId, transferId))
    }
}

/** A file on disk to send. */
class FileSendItem(override val path: String, private val file: Path) : SendItem {
    override val size: Long = Files.size(file)
    override val mtime: Long = Files.getLastModifiedTime(file).toMillis()

    override fun open(): RandomReader {
        val ch = FileChannel.open(file, StandardOpenOption.READ)
        return object : RandomReader {
            override fun read(position: Long, buf: ByteArray, off: Int, len: Int) = ch.read(ByteBuffer.wrap(buf, off, len), position)
            override fun close() = ch.close()
        }
    }

    companion object {
        /** Files keep their name; folders keep their structure under the folder's own name. */
        fun collect(paths: List<Path>): List<FileSendItem> = paths.flatMap { p ->
            if (Files.isDirectory(p)) {
                val base = p.parent ?: p
                Files.walk(p).use { s ->
                    s.filter { Files.isRegularFile(it) }.sorted().collect(java.util.stream.Collectors.toList())
                        .map { FileSendItem(base.relativize(it).joinToString("/") { seg -> seg.toString() }, it) }
                }
            } else listOf(FileSendItem(p.fileName.toString(), p))
        }
    }
}
