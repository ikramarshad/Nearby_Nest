package io.github.ikramarshad.nearbynest.core.transfer

import io.github.ikramarshad.nearbynest.core.protocol.Offer
import kotlinx.serialization.Serializable
import java.io.Closeable

/** Random-access source of one file being sent. */
interface RandomReader : Closeable {
    /** Reads up to len bytes at position. Returns bytes read, or -1 at end of file. */
    fun read(position: Long, buf: ByteArray, off: Int, len: Int): Int
}

/** A file the user chose to send. */
interface SendItem {
    /** Relative path with '/' separators, for example "Photos/2026/a.jpg". */
    val path: String
    val size: Long
    /** Last-modified time in ms since epoch, or 0 if unknown. Used to detect a changed source on resume. */
    val mtime: Long
    fun open(): RandomReader
}

/** A file being received. Written at any offset, then committed under a name that never overwrites. */
interface PartialFile : Closeable {
    fun write(position: Long, buf: ByteArray, off: Int, len: Int)
    fun read(position: Long, buf: ByteArray, off: Int, len: Int): Int
    /** Flushes written bytes to the storage device. */
    fun sync()
    /** Moves the file into its final place under a free name. Returns where it ended up, for display. */
    fun commit(): String
    /** Deletes the partial data. */
    fun discard()
}

/** Platform storage for incoming files (MediaStore on Android, a folder on Windows). */
interface ReceiveStore {
    fun freeBytes(): Long
    /** True if a top-level file or folder with this name already exists in the save location. */
    fun topLevelExists(name: String): Boolean
    /**
     * Opens or creates the partial file for one item. [segments] are already sanitized and use
     * the top-level name chosen for this transfer. Re-opening the same key must return the same data.
     */
    fun openPartial(peerId: String, transferId: String, index: Int, segments: List<String>, size: Long): PartialFile
    fun loadResume(peerId: String, transferId: String): ResumeState?
    fun saveResume(state: ResumeState)
    fun deleteResume(peerId: String, transferId: String)
}

/** What the receiver keeps to resume a broken transfer. */
@Serializable
data class ResumeState(
    val peerId: String,
    val transferId: String,
    val offer: Offer,
    /** Original top-level name -> name used on this device. */
    val topNames: Map<String, String>,
    /** File index -> (block -> SHA-256 hex) for blocks verified and flushed to disk. */
    val verified: Map<Int, Map<Int, String>>,
    /** Files already committed. */
    val committed: Set<Int> = emptySet(),
    val createdAt: Long,
)
