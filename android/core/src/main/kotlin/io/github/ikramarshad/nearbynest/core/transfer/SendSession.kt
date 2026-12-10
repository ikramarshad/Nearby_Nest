package io.github.ikramarshad.nearbynest.core.transfer

import io.github.ikramarshad.nearbynest.core.crypto.Hex
import io.github.ikramarshad.nearbynest.core.net.Connection
import io.github.ikramarshad.nearbynest.core.protocol.Accept
import io.github.ikramarshad.nearbynest.core.protocol.BlockEnd
import io.github.ikramarshad.nearbynest.core.protocol.BlockNack
import io.github.ikramarshad.nearbynest.core.protocol.Cancel
import io.github.ikramarshad.nearbynest.core.protocol.Decline
import io.github.ikramarshad.nearbynest.core.protocol.ErrorCodes
import io.github.ikramarshad.nearbynest.core.protocol.FileAck
import io.github.ikramarshad.nearbynest.core.protocol.FileEnd
import io.github.ikramarshad.nearbynest.core.protocol.Join
import io.github.ikramarshad.nearbynest.core.protocol.Offer
import io.github.ikramarshad.nearbynest.core.protocol.OfferItem
import io.github.ikramarshad.nearbynest.core.protocol.Protocol
import io.github.ikramarshad.nearbynest.core.protocol.ProtocolException
import io.github.ikramarshad.nearbynest.core.protocol.Resume
import io.github.ikramarshad.nearbynest.core.protocol.TransferDone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

interface SendListener {
    fun onWaitingForAccept() {}
    fun onAccepted(alreadyDeliveredBytes: Long) {}
    /** Bytes written to the network so far (not yet confirmed). */
    fun onProgress(sentBytes: Long, totalBytes: Long) {}
    /** The receiver verified this file and saved it. Only now should the UI call it delivered. */
    fun onFileDelivered(index: Int, fileHash: String) {}
    fun onComplete() {}
    fun onDeclined(reason: String) {}
    /** [resumable] is true when calling [SendSession.run] again with resume = true can continue. */
    fun onFailed(reason: String, resumable: Boolean) {}
}

class SendFailure(val reason: String, val resumable: Boolean) : Exception(reason)

/**
 * Sends files to one receiver. [connector] returns a new trusted connection (handshake done).
 * [run] blocks until the transfer is complete, declined, failed or cancelled.
 */
class SendSession(
    private val items: List<SendItem>,
    private val connector: () -> Connection,
    private val listener: SendListener,
    val transferId: String = UUID.randomUUID().toString(),
    private val maxLanes: Int = Protocol.MAX_LANES,
) {
    private class Job(val file: Int, val block: Int)

    private inner class FileSend(val index: Int, val item: SendItem) {
        val blockCount = Blocks.count(item.size)
        val hashes = arrayOfNulls<ByteArray>(blockCount)
        val sentOnce = ConcurrentHashMap.newKeySet<Int>()
        var toSend = 0
        @Volatile var delivered = false
        val fileEndSent = AtomicBoolean(false)

        fun maybeSendFileEnd(control: Connection) {
            if (sentOnce.size < toSend) return
            if (!fileEndSent.compareAndSet(false, true)) return
            val hash = synchronized(this) { Blocks.fileHash(hashes.map { it!! }, item.size) }
            control.send(FileEnd(index, item.size, hash))
        }
    }

    private val queue = LinkedBlockingQueue<Job>()
    private val retries = ConcurrentHashMap<Long, AtomicInteger>()
    private val lanes = CopyOnWriteArrayList<Connection>()
    private val stop = AtomicBoolean(false)
    private val sentBytes = AtomicLong(0)
    @Volatile private var failure: SendFailure? = null
    @Volatile private var control: Connection? = null
    private lateinit var files: List<FileSend>

    val offer: Offer = Offer(
        transferId = transferId,
        kind = Offer.KIND_FILES,
        items = items.mapIndexed { i, it -> OfferItem(i, it.path, it.size, it.mtime) },
        totalSize = items.sumOf { it.size },
        totalCount = items.size,
    )

    /** Runs the transfer. With [resume] = true it asks the receiver to continue a broken transfer. */
    @Volatile private var ended = java.util.concurrent.CountDownLatch(0)

    fun run(resume: Boolean = false) {
        ended = java.util.concurrent.CountDownLatch(1)
        stop.set(false); failure = null
        queue.clear(); retries.clear(); lanes.clear(); sentBytes.set(0)
        files = items.mapIndexed { i, it -> FileSend(i, it) }
        val workers = ArrayList<Thread>()
        try {
            val c = connector()
            control = c
            lanes.add(c)
            c.startPings()
            c.send(if (resume) Resume(transferId) else offer)
            listener.onWaitingForAccept()
            val reply = c.receive()
            if (reply is Decline) {
                c.close()
                if (resume && reply.reason == Decline.UNKNOWN_TRANSFER) throw SendFailure("receiver has no partial data; send again", false)
                listener.onDeclined(reply.reason); return
            }
            val accept = reply as? Accept ?: throw ProtocolException(ErrorCodes.BAD_FRAME, "expected accept")
            val already = plan(accept)
            listener.onAccepted(already)
            // Empty files, and files the receiver already has every block of, need only file_end.
            files.filter { !it.delivered && it.toSend == 0 }.forEach { it.maybeSendFileEnd(c) }

            val remaining = offer.totalSize - already
            val laneCount = when {
                queue.isEmpty() -> 1
                remaining < Protocol.MULTI_LANE_THRESHOLD -> 1
                else -> minOf(maxLanes, accept.lanes, queue.size).coerceAtLeast(1)
            }
            workers.add(worker(c))
            repeat(laneCount - 1) {
                val lane = connector()
                lane.send(Join(transferId, accept.laneToken))
                lanes.add(lane)
                workers.add(worker(lane))
            }
            workers.forEach { it.start() }
            readControl(c)
        } catch (e: SendFailure) {
            failure = failure ?: e
        } catch (e: ProtocolException) {
            failure = failure ?: SendFailure(describe(e), e.code != ErrorCodes.INCOMPATIBLE_VERSION && e.code != ErrorCodes.NOT_PAIRED)
        } catch (e: Exception) {
            failure = failure ?: SendFailure(if (stop.get()) "cancelled" else "connection lost: ${e.message}", !stop.get())
        } finally {
            ended.countDown()
            stop.set(true)
            lanes.forEach { it.close() }
            workers.forEach { runCatching { it.join(5000) } }
        }
        val f = failure
        if (f == null) listener.onComplete() else listener.onFailed(f.reason, f.resumable)
    }

    private fun describe(e: ProtocolException) = when (e.code) {
        ErrorCodes.DISK_FULL -> "receiver is out of storage"
        ErrorCodes.NOT_PAIRED -> "not paired with this device"
        else -> e.message ?: e.code
    }

    /** Fills the queue from accept. Verifies blocks the receiver already has against the source. */
    private fun plan(accept: Accept): Long {
        var already = 0L
        val buf = ByteArray(offer.blockSize)
        for (fb in accept.files) {
            val f = files.getOrNull(fb.index) ?: throw ProtocolException(ErrorCodes.BAD_FRAME, "accept names unknown file")
            if (fb.done) { f.delivered = true; already += f.item.size; continue }
            if (fb.have.isNotEmpty()) {
                f.item.open().use { r ->
                    for (h in fb.have) {
                        if (h.block !in 0 until f.blockCount) throw ProtocolException(ErrorCodes.BAD_FRAME, "bad block")
                        val len = Blocks.length(f.item.size, h.block)
                        readFully(r, Blocks.start(h.block), buf, len)
                        val mine = Blocks.blockHash(buf, 0, len)
                        if (Hex.encode(mine) != h.sha256) throw SendFailure("a file changed since the transfer started; send again", false)
                        f.hashes[h.block] = mine
                        already += len
                    }
                }
            }
            val missing = Blocks.fromRanges(fb.missing, f.blockCount)
            f.toSend = missing.size
            missing.forEach { queue.add(Job(f.index, it)) }
        }
        if (accept.files.size != files.size) throw ProtocolException(ErrorCodes.BAD_FRAME, "accept does not list every file")
        sentBytes.set(already)
        return already
    }

    private fun readFully(r: RandomReader, pos: Long, buf: ByteArray, len: Int) {
        var n = 0
        while (n < len) {
            val k = r.read(pos + n, buf, n, len - n)
            if (k <= 0) throw SendFailure("a file got shorter while sending; send again", false)
            n += k
        }
    }

    private fun worker(lane: Connection) = Thread({
        val buf = ByteArray(offer.blockSize)
        var openIndex = -1
        var reader: RandomReader? = null
        try {
            while (!stop.get()) {
                val job = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val f = files[job.file]
                if (openIndex != job.file) {
                    reader?.close()
                    reader = f.item.open()
                    openIndex = job.file
                }
                val start = Blocks.start(job.block)
                val len = Blocks.length(f.item.size, job.block)
                readFully(reader!!, start, buf, len)
                val hash = Blocks.blockHash(buf, 0, len)
                synchronized(f) {
                    val prev = f.hashes[job.block]
                    if (prev != null && !prev.contentEquals(hash)) throw SendFailure("a file changed while sending; send again", false)
                    f.hashes[job.block] = hash
                }
                var off = 0
                while (off < len) {
                    val n = minOf(Protocol.FRAME_CHUNK, len - off)
                    lane.writer.writeData(job.file, start + off, buf, off, n)
                    off += n
                    listener.onProgress(sentBytes.addAndGet(n.toLong()), offer.totalSize)
                }
                lane.send(BlockEnd(job.file, job.block, Hex.encode(hash)))
                f.sentOnce.add(job.block)
                f.maybeSendFileEnd(control!!)
            }
        } catch (e: SendFailure) {
            abort(e)
        } catch (e: Exception) {
            if (!stop.get()) abort(SendFailure("connection lost: ${e.message}", true))
        } finally {
            runCatching { reader?.close() }
        }
    }, "nn-send-lane").apply { isDaemon = true }

    private fun abort(f: SendFailure) {
        if (failure == null) failure = f
        if (stop.compareAndSet(false, true)) {
            if (!f.resumable) runCatching { control?.send(Cancel(transferId, f.reason)) }
            lanes.forEach { it.close() }
        }
    }

    private fun readControl(c: Connection) {
        while (!stop.get()) {
            when (val m = c.receive()) {
                is FileAck -> {
                    val f = files.getOrNull(m.index) ?: throw ProtocolException(ErrorCodes.BAD_FRAME, "ack for unknown file")
                    if (!m.ok) throw SendFailure("receiver could not verify ${f.item.path}: ${m.reason}", false)
                    if (!f.delivered) {
                        f.delivered = true
                        val hash = synchronized(f) { Blocks.fileHash(f.hashes.map { it!! }, f.item.size) }
                        listener.onFileDelivered(m.index, hash)
                    }
                    if (files.all { it.delivered }) {
                        c.send(TransferDone(transferId))
                        stop.set(true)
                        return
                    }
                }
                is BlockNack -> {
                    val key = (m.index.toLong() shl 32) or m.block.toLong()
                    val n = retries.getOrPut(key) { AtomicInteger() }.incrementAndGet()
                    if (n > Protocol.BLOCK_MAX_RETRIES) throw SendFailure("block kept failing its check; network may be corrupting data", true)
                    files.getOrNull(m.index) ?: throw ProtocolException(ErrorCodes.BAD_FRAME, "nack for unknown file")
                    queue.add(Job(m.index, m.block))
                }
                is Cancel -> throw SendFailure("cancelled by receiver", false)
                else -> throw ProtocolException(ErrorCodes.BAD_FRAME, "unexpected ${m::class.simpleName}")
            }
        }
    }

    /** Cancels from this side. The receiver deletes partial files. */
    fun cancel() {
        if (failure == null) failure = SendFailure("cancelled", false)
        val c = control
        if (stop.compareAndSet(false, true)) {
            runCatching { c?.send(Cancel(transferId, "user")) }
        }
        lanes.filter { it !== c }.forEach { it.close() }
        // Let the receiver read the cancel and close first: closing now could reset the connection
        // and drop the message, and the receiver would keep the partial files for a resume.
        ended.await(2, java.util.concurrent.TimeUnit.SECONDS)
        lanes.forEach { it.close() }
    }

    companion object {
        /** Sends a text snippet. Returns null on success, or the decline reason. */
        fun sendText(conn: Connection, text: String): String? {
            val offer = Offer(UUID.randomUUID().toString(), Offer.KIND_TEXT, text = text)
            conn.send(offer)
            return when (val r = conn.receive()) {
                is Accept -> null
                is Decline -> r.reason
                else -> throw ProtocolException(ErrorCodes.BAD_FRAME, "unexpected ${r::class.simpleName}")
            }.also { conn.close() }
        }
    }
}
