package io.github.ikramarshad.nearbynest.core.transfer

import io.github.ikramarshad.nearbynest.core.crypto.Hex
import io.github.ikramarshad.nearbynest.core.crypto.constantTimeEquals
import io.github.ikramarshad.nearbynest.core.net.Connection
import io.github.ikramarshad.nearbynest.core.net.TrustedDevice
import io.github.ikramarshad.nearbynest.core.protocol.Accept
import io.github.ikramarshad.nearbynest.core.protocol.BlockEnd
import io.github.ikramarshad.nearbynest.core.protocol.BlockNack
import io.github.ikramarshad.nearbynest.core.protocol.Cancel
import io.github.ikramarshad.nearbynest.core.protocol.Decline
import io.github.ikramarshad.nearbynest.core.protocol.ErrorCodes
import io.github.ikramarshad.nearbynest.core.protocol.ErrorMessage
import io.github.ikramarshad.nearbynest.core.protocol.FileAck
import io.github.ikramarshad.nearbynest.core.protocol.FileBlocks
import io.github.ikramarshad.nearbynest.core.protocol.FileEnd
import io.github.ikramarshad.nearbynest.core.protocol.Frame
import io.github.ikramarshad.nearbynest.core.protocol.HaveBlock
import io.github.ikramarshad.nearbynest.core.protocol.MessageCodec
import io.github.ikramarshad.nearbynest.core.protocol.Offer
import io.github.ikramarshad.nearbynest.core.protocol.Ping
import io.github.ikramarshad.nearbynest.core.protocol.Pong
import io.github.ikramarshad.nearbynest.core.protocol.Protocol
import io.github.ikramarshad.nearbynest.core.protocol.ProtocolException
import io.github.ikramarshad.nearbynest.core.protocol.TransferDone
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** UI callbacks for incoming transfers. Called from network threads. */
interface ReceiveListener {
    /** Blocks until the user (or auto-accept) decides. Return true to accept. */
    fun onOffer(peer: TrustedDevice, offer: Offer): Boolean
    fun onText(peer: TrustedDevice, text: String) {}
    fun onStarted(peer: TrustedDevice, offer: Offer, alreadyVerifiedBytes: Long) {}
    /** Bytes received and hash-checked so far. */
    fun onProgress(transferId: String, verifiedBytes: Long, totalBytes: Long) {}
    /** The file is complete, verified and in its final place. Only now should the UI call it received. */
    fun onFileReceived(transferId: String, index: Int, location: String, fileHash: String) {}
    fun onComplete(transferId: String) {}
    /** [resumable] is true when partial data was kept and the sender can resume. */
    fun onFailed(transferId: String, reason: String, resumable: Boolean) {}
}

/** Open receive sessions by transfer ID, so extra lanes can join. */
class SessionRegistry {
    private val map = ConcurrentHashMap<String, ReceiveSession>()
    fun put(s: ReceiveSession) { map[s.transferId] = s }
    fun get(id: String) = map[id]
    fun remove(s: ReceiveSession) { map.remove(s.transferId, s) }

    /** Waits until no session with this id is registered, or the timeout passes. */
    fun waitGone(id: String, timeoutMs: Long): Boolean {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        while (map.containsKey(id)) {
            if (System.nanoTime() > until) return false
            Thread.sleep(20)
        }
        return true
    }
}

class ReceiveSession private constructor(
    private val peer: TrustedDevice,
    private val control: Connection,
    private val store: ReceiveStore,
    private val listener: ReceiveListener,
    private val registry: SessionRegistry,
    private val offer: Offer,
    private val topNames: Map<String, String>,
    private val createdAt: Long,
) {
    val transferId: String get() = offer.transferId
    private val laneToken = Hex.encode(ByteArray(16).also { SecureRandom().nextBytes(it) })
    private val files: List<FileState>
    private val lanes = CopyOnWriteArrayList<Connection>()
    private val finished = AtomicBoolean(false)
    private val verifiedBytes = AtomicLong(0)
    private val sinceCheckpoint = AtomicInteger(0)
    private val checkpointLock = Any()

    init {
        files = offer.items.map { item ->
            val segs = PathRules.sanitize(item.path)!!.toMutableList()
            segs[0] = topNames[segs[0]] ?: segs[0]
            FileState(item.index, segs, item.size, Blocks.count(item.size))
        }
    }

    private inner class FileState(val index: Int, val segments: List<String>, val size: Long, val blockCount: Int) {
        val hashes = arrayOfNulls<ByteArray>(blockCount)
        var verified = 0
        var fileEnd: FileEnd? = null
        var done = false
        var committed = false
        private var partial: PartialFile? = null

        @Synchronized fun partial(): PartialFile =
            partial ?: if (finished.get() && !done) throw IOException("transfer ended") else store.openPartial(peer.id, transferId, index, segments, size).also { partial = it }

        @Synchronized fun openPartialOrNull() = partial

        @Synchronized fun markVerified(block: Int, hash: ByteArray): Boolean {
            if (hashes[block] != null) return false
            hashes[block] = hash
            verified++
            return true
        }

        @Synchronized fun closePartial() { partial?.let { runCatching { it.close() } }; partial = null }
    }

    private fun file(index: Int): FileState =
        files.getOrNull(index) ?: throw ProtocolException(ErrorCodes.BAD_FRAME, "no file $index")

    /** Sends accept and runs the control lane until the transfer ends. */
    private fun run(alreadyVerified: Long) {
        registry.put(this)
        lanes.add(control)
        val accept = Accept(transferId, laneToken, Protocol.MAX_LANES, files.map { f ->
            if (f.committed) {
                FileBlocks(f.index, done = true)
            } else {
                val missing = (0 until f.blockCount).filter { f.hashes[it] == null }
                val have = (0 until f.blockCount).mapNotNull { b -> f.hashes[b]?.let { HaveBlock(b, Hex.encode(it)) } }
                FileBlocks(f.index, Blocks.toRanges(missing), have)
            }
        })
        control.send(accept)
        listener.onStarted(peer, offer, alreadyVerified)
        verifiedBytes.set(alreadyVerified)
        try {
            runLane(control, isControl = true)
            if (!finished.get()) fail("connection lost", resumable = true)
        } catch (e: Exception) {
            if (!finished.get()) {
                when (e) {
                    is ProtocolException -> { control.sendError(e.code, e.message ?: ""); fail(e.message ?: e.code, resumable = e.code != ErrorCodes.DISK_FULL) }
                    is IOException -> fail(if (isDiskFull(e)) ErrorCodes.DISK_FULL else "connection lost", resumable = true)
                    else -> { control.sendError(ErrorCodes.INTERNAL, e.toString()); fail(e.toString(), resumable = true) }
                }
            }
        } finally {
            registry.remove(this)
        }
    }

    /** Called by the server for a `join` on a new connection. Blocks until the lane closes. */
    fun addLane(conn: Connection, token: String) {
        if (!constantTimeEquals(token.toByteArray(), laneToken.toByteArray()) || finished.get()) {
            conn.close(); return
        }
        lanes.add(conn)
        try {
            runLane(conn, isControl = false)
        } catch (e: Exception) {
            // A dropped data lane alone is left to the control lane, which sees either cancel or the end of
            // the stream. Anything else (bad data, disk full) ends the transfer here.
            if (e is IOException && !isDiskFull(e)) return
            if (!finished.get()) {
                if (e is ProtocolException) control.sendError(e.code, e.message ?: "")
                fail(if (e is IOException && isDiskFull(e)) ErrorCodes.DISK_FULL else "lane failed: ${e.message}", resumable = true)
            }
        } finally {
            conn.close()
        }
    }

    private class LaneBlock(val file: Int, val block: Int, val end: Long, var next: Long) {
        val md: MessageDigest = MessageDigest.getInstance("SHA-256")
    }

    private fun runLane(conn: Connection, isControl: Boolean) {
        var cur: LaneBlock? = null
        while (!finished.get()) {
            val frame = conn.reader.read() ?: return
            when (frame) {
                is Frame.Data -> {
                    val f = file(frame.fileIndex)
                    if (f.committed) throw ProtocolException(ErrorCodes.BAD_FRAME, "data for finished file")
                    val c = cur
                    val lb = if (c != null && c.file == frame.fileIndex && c.next == frame.offset) c else {
                        if (frame.offset % offer.blockSize != 0L) throw ProtocolException(ErrorCodes.BAD_FRAME, "data not at block start")
                        val block = (frame.offset / offer.blockSize).toInt()
                        if (block >= f.blockCount) throw ProtocolException(ErrorCodes.BAD_FRAME, "block out of range")
                        LaneBlock(f.index, block, frame.offset + Blocks.length(f.size, block, offer.blockSize), frame.offset)
                    }
                    if (frame.offset + frame.length > lb.end) throw ProtocolException(ErrorCodes.BAD_FRAME, "data past block end")
                    f.partial().write(frame.offset, frame.buffer, 0, frame.length)
                    lb.md.update(frame.buffer, 0, frame.length)
                    lb.next += frame.length
                    cur = lb
                }
                is Frame.Control -> when (val m = MessageCodec.decode(frame.json)) {
                    is BlockEnd -> {
                        val lb = cur
                        cur = null
                        val f = file(m.index)
                        if (lb == null || lb.file != m.index || lb.block != m.block || lb.next != lb.end) {
                            throw ProtocolException(ErrorCodes.BAD_FRAME, "block_end without its data")
                        }
                        val got = lb.md.digest()
                        if (constantTimeEquals(got, Hex.decode(m.sha256))) {
                            if (f.markVerified(m.block, got)) {
                                val total = verifiedBytes.addAndGet(Blocks.length(f.size, m.block, offer.blockSize).toLong())
                                listener.onProgress(transferId, total, offer.totalSize)
                                if (sinceCheckpoint.incrementAndGet() >= CHECKPOINT_BLOCKS) checkpoint()
                            }
                            tryComplete(f)
                        } else {
                            control.send(BlockNack(m.index, m.block))
                        }
                    }
                    is FileEnd -> {
                        val f = file(m.index)
                        synchronized(f) { f.fileEnd = m }
                        tryComplete(f)
                    }
                    is TransferDone -> {
                        if (!isControl) throw ProtocolException(ErrorCodes.BAD_FRAME, "transfer_done on data lane")
                        if (files.all { it.committed }) {
                            finish()
                            listener.onComplete(transferId)
                        } else {
                            throw ProtocolException(ErrorCodes.BAD_FRAME, "transfer_done before all files verified")
                        }
                        return
                    }
                    is Cancel -> {
                        cancelled("cancelled by sender")
                        return
                    }
                    is Ping -> conn.send(Pong(m.t))
                    is Pong -> {}
                    is ErrorMessage -> {
                        fail("sender error: ${m.code} ${m.message}", resumable = true)
                        return
                    }
                    else -> throw ProtocolException(ErrorCodes.BAD_FRAME, "unexpected ${m::class.simpleName}")
                }
            }
        }
    }

    /** Commits a file once all blocks are verified and file_end has arrived. */
    private fun tryComplete(f: FileState) {
        val committed: Pair<String, String> = synchronized(f) {
            val end = f.fileEnd ?: return
            if (f.done || f.verified < f.blockCount) return
            f.done = true
            val p = f.partial()
            p.sync()
            val hash = Blocks.fileHash(f.hashes.map { it!! }, f.size)
            if (end.size != f.size || hash != end.fileHash) {
                p.discard()
                control.send(FileAck(f.index, false, "hash_mismatch"))
                throw ProtocolException(ErrorCodes.BAD_FRAME, "file ${f.index} hash mismatch")
            }
            val location = p.commit()
            f.committed = true
            f.closePartial()
            location to hash
        }
        // Outside the file lock: checkpoint takes every file's lock in turn.
        checkpoint()
        control.send(FileAck(f.index, true))
        listener.onFileReceived(transferId, f.index, committed.first, committed.second)
    }

    /** Flushes partial files, then records which blocks are safely on disk. */
    private fun checkpoint() {
        synchronized(checkpointLock) {
            sinceCheckpoint.set(0)
            val snapshot = files.associate { f ->
                f.index to synchronized(f) {
                    (0 until f.blockCount).mapNotNull { b -> f.hashes[b]?.let { b to Hex.encode(it) } }.toMap()
                }
            }
            val committed = files.filter { it.committed }.map { it.index }.toSet()
            files.forEach { f -> f.openPartialOrNull()?.let { runCatching { it.sync() } } }
            store.saveResume(ResumeState(peer.id, transferId, offer, topNames,
                snapshot.filterValues { it.isNotEmpty() }, committed, createdAt))
        }
    }

    private fun finish() {
        if (!finished.compareAndSet(false, true)) return
        store.deleteResume(peer.id, transferId)
        files.forEach { it.closePartial() }
        lanes.forEach { it.close() }
    }

    private fun fail(reason: String, resumable: Boolean) {
        if (!finished.compareAndSet(false, true)) return
        if (resumable) runCatching { checkpoint() }
        lanes.forEach { it.close() }
        files.forEach { it.closePartial() }
        if (!resumable) discardAll()
        listener.onFailed(transferId, reason, resumable)
    }

    private fun cancelled(reason: String) {
        if (!finished.compareAndSet(false, true)) return
        lanes.forEach { it.close() }
        discardAll()
        listener.onFailed(transferId, reason, false)
    }

    private fun discardAll() {
        files.filter { !it.committed }.forEach { f ->
            runCatching { (f.openPartialOrNull() ?: store.openPartial(peer.id, transferId, f.index, f.segments, f.size)).discard() }
            f.closePartial()
        }
        runCatching { store.deleteResume(peer.id, transferId) }
    }

    /** Ends a session whose sender has reconnected to resume it; verified blocks are kept. */
    private fun supersede() {
        fail("connection lost", resumable = true)
        runCatching { control.close() }
    }

    /** Cancels from this side (user pressed Cancel). */
    fun cancel() {
        runCatching { control.send(Cancel(transferId, "user")) }
        cancelled("cancelled")
    }

    companion object {
        private const val CHECKPOINT_BLOCKS = 8

        fun isDiskFull(e: IOException): Boolean {
            val m = (e.message ?: "").lowercase()
            return "no space" in m || "enospc" in m || "disk full" in m || "not enough space" in m
        }

        /** Validates an offer. Returns a decline reason, or null if it is acceptable. */
        fun validate(offer: Offer): String? {
            if (offer.kind == Offer.KIND_TEXT) {
                return if ((offer.text?.toByteArray(Charsets.UTF_8)?.size ?: Int.MAX_VALUE) <= Protocol.MAX_TEXT_BYTES) null else Decline.TOO_LARGE
            }
            if (offer.kind != Offer.KIND_FILES) return "bad_offer"
            if (offer.items.isEmpty() || offer.items.size > Protocol.MAX_ITEMS) return Decline.TOO_LARGE
            if (offer.blockSize != Protocol.BLOCK_SIZE) return "bad_offer"
            if (offer.totalCount != offer.items.size) return "bad_offer"
            var total = 0L
            val seen = HashSet<String>()
            offer.items.forEachIndexed { i, item ->
                if (item.index != i || item.size < 0) return "bad_offer"
                val segs = PathRules.sanitize(item.path) ?: return "bad_path"
                if (!seen.add(segs.joinToString("/").lowercase())) return "bad_path"
                total += item.size
            }
            if (total != offer.totalSize) return "bad_offer"
            return null
        }

        /** Handles a fresh `offer`. Blocks until the transfer ends. */
        fun handleOffer(peer: TrustedDevice, conn: Connection, offer: Offer, store: ReceiveStore,
                        listener: ReceiveListener, registry: SessionRegistry) {
            validate(offer)?.let { conn.send(Decline(offer.transferId, it)); return }
            if (!listener.onOffer(peer, offer)) { conn.send(Decline(offer.transferId, Decline.USER)); return }
            if (offer.kind == Offer.KIND_TEXT) {
                listener.onText(peer, offer.text!!)
                conn.send(Accept(offer.transferId, "", 0, emptyList()))
                return
            }
            if (store.freeBytes() < offer.totalSize) { conn.send(Decline(offer.transferId, Decline.DISK_FULL)); return }
            val tops = LinkedHashMap<String, String>()
            val used = HashSet<String>()
            offer.items.forEach { item ->
                val top = PathRules.sanitize(item.path)!![0]
                if (top !in tops) {
                    val name = PathRules.unique(top) { store.topLevelExists(it) || it.lowercase() in used }
                    tops[top] = name
                    used.add(name.lowercase())
                }
            }
            ReceiveSession(peer, conn, store, listener, registry, offer, tops, System.currentTimeMillis()).run(0)
        }

        /** Handles `resume`: answers with the blocks still missing, without asking the user again. */
        fun handleResume(peer: TrustedDevice, conn: Connection, transferId: String, store: ReceiveStore,
                         listener: ReceiveListener, registry: SessionRegistry) {
            // The sender only resumes after its old connection broke. If this side has not noticed yet,
            // end the old session now (keeping its verified blocks) instead of refusing the resume.
            registry.get(transferId)?.takeIf { it.peer.id == peer.id }?.let {
                it.supersede()
                registry.waitGone(transferId, 5000)
            }
            val state = store.loadResume(peer.id, transferId)
            if (state == null || registry.get(transferId) != null) {
                conn.send(Decline(transferId, Decline.UNKNOWN_TRANSFER)); return
            }
            val s = ReceiveSession(peer, conn, store, listener, registry, state.offer, state.topNames, state.createdAt)
            var have = 0L
            val buf = ByteArray(state.offer.blockSize)
            for (f in s.files) {
                if (f.index in state.committed) { f.committed = true; f.done = true; have += f.size; continue }
                val blocks = state.verified[f.index] ?: continue
                // Re-hash what is on disk; anything that does not match is fetched again.
                for ((b, hex) in blocks) {
                    if (b >= f.blockCount) continue
                    val len = Blocks.length(f.size, b, state.offer.blockSize)
                    val p = f.partial()
                    var read = 0
                    while (read < len) {
                        val n = p.read(Blocks.start(b, state.offer.blockSize) + read, buf, read, len - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read == len) {
                        val h = Blocks.blockHash(buf, 0, len)
                        if (Hex.encode(h) == hex) { f.markVerified(b, h); have += len }
                    }
                }
            }
            val remaining = state.offer.totalSize - have
            if (store.freeBytes() < remaining) { conn.send(Decline(transferId, Decline.DISK_FULL)); return }
            s.run(have)
        }
    }
}
