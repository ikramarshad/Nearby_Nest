package io.github.ikramarshad.nearbynest.core.protocol

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/** A decoded frame. Data frames reuse the reader's buffer, so copy bytes before the next read. */
sealed class Frame {
    data class Control(val json: String) : Frame()
    class Data(val fileIndex: Int, val offset: Long, val buffer: ByteArray, val length: Int) : Frame()
}

/**
 * Reads frames: type (1 byte) | length (uint32 big-endian) | payload.
 * Not thread-safe; each connection has one reader thread.
 */
class FrameReader(input: InputStream) {
    private val input = DataInputStream(input)
    private val dataBuffer = ByteArray(Protocol.MAX_DATA_BYTES)

    /** Returns null on a clean end of stream before a new frame starts. */
    fun read(): Frame? {
        val type = input.read()
        if (type < 0) return null
        val length = input.readInt().toLong() and 0xFFFFFFFFL
        return when (type.toByte()) {
            Protocol.FRAME_CONTROL -> {
                if (length > Protocol.MAX_CONTROL_BYTES) throw ProtocolException(ErrorCodes.BAD_FRAME, "control frame too large: $length")
                val bytes = ByteArray(length.toInt())
                input.readFully(bytes)
                Frame.Control(bytes.toString(Charsets.UTF_8))
            }
            Protocol.FRAME_DATA -> {
                if (length < Protocol.DATA_HEADER_BYTES || length > Protocol.DATA_HEADER_BYTES + Protocol.MAX_DATA_BYTES) {
                    throw ProtocolException(ErrorCodes.BAD_FRAME, "bad data frame length: $length")
                }
                val fileIndex = input.readInt()
                val offset = input.readLong()
                if (fileIndex < 0 || offset < 0) throw ProtocolException(ErrorCodes.BAD_FRAME, "negative index or offset")
                val n = (length - Protocol.DATA_HEADER_BYTES).toInt()
                input.readFully(dataBuffer, 0, n)
                Frame.Data(fileIndex, offset, dataBuffer, n)
            }
            else -> throw ProtocolException(ErrorCodes.BAD_FRAME, "unknown frame type $type")
        }
    }

    fun readOrThrow(): Frame = read() ?: throw EOFException("connection closed")
}

/** Writes frames. Thread-safe: whole frames are written under a lock. */
class FrameWriter(private val output: OutputStream) {
    private val lock = Any()
    private val header = ByteArray(1 + 4 + Protocol.DATA_HEADER_BYTES)

    fun writeControl(json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        require(bytes.size <= Protocol.MAX_CONTROL_BYTES) { "control message too large" }
        synchronized(lock) {
            header[0] = Protocol.FRAME_CONTROL
            putInt(header, 1, bytes.size)
            output.write(header, 0, 5)
            output.write(bytes)
            output.flush()
        }
    }

    fun writeData(fileIndex: Int, offset: Long, buf: ByteArray, off: Int, len: Int) {
        require(len in 0..Protocol.MAX_DATA_BYTES)
        synchronized(lock) {
            header[0] = Protocol.FRAME_DATA
            putInt(header, 1, Protocol.DATA_HEADER_BYTES + len)
            putInt(header, 5, fileIndex)
            putLong(header, 9, offset)
            output.write(header, 0, header.size)
            output.write(buf, off, len)
            // No flush: the next control frame or block_end flushes.
        }
    }

    fun flush() = synchronized(lock) { output.flush() }

    companion object {
        fun putInt(b: ByteArray, at: Int, v: Int) {
            b[at] = (v ushr 24).toByte(); b[at + 1] = (v ushr 16).toByte()
            b[at + 2] = (v ushr 8).toByte(); b[at + 3] = v.toByte()
        }
        fun putLong(b: ByteArray, at: Int, v: Long) {
            for (i in 0 until 8) b[at + i] = (v ushr (56 - 8 * i)).toByte()
        }
    }
}
