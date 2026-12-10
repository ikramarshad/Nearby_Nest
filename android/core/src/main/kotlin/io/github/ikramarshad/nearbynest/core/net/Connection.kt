package io.github.ikramarshad.nearbynest.core.net

import io.github.ikramarshad.nearbynest.core.protocol.ErrorCodes
import io.github.ikramarshad.nearbynest.core.protocol.ErrorMessage
import io.github.ikramarshad.nearbynest.core.protocol.Frame
import io.github.ikramarshad.nearbynest.core.protocol.FrameReader
import io.github.ikramarshad.nearbynest.core.protocol.FrameWriter
import io.github.ikramarshad.nearbynest.core.protocol.Hello
import io.github.ikramarshad.nearbynest.core.protocol.Message
import io.github.ikramarshad.nearbynest.core.protocol.MessageCodec
import io.github.ikramarshad.nearbynest.core.protocol.Ping
import io.github.ikramarshad.nearbynest.core.protocol.Pong
import io.github.ikramarshad.nearbynest.core.protocol.Protocol
import io.github.ikramarshad.nearbynest.core.protocol.ProtocolException
import io.github.ikramarshad.nearbynest.core.protocol.send
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** One TLS connection after the handshake, with frame I/O and the peer's hello. */
class Connection(
    val socket: Socket,
    val peerFingerprint: String,
) : Closeable {
    val reader = FrameReader(BufferedInputStream(socket.getInputStream(), 256 * 1024))
    val writer = FrameWriter(BufferedOutputStream(socket.getOutputStream(), 256 * 1024))
    lateinit var peer: Hello
        private set
    var version: Int = 0
        private set
    @Volatile var closed = false
        private set
    private var pinger: ScheduledFuture<*>? = null

    fun send(m: Message) = writer.send(m)

    /** Reads the next control message. Data frames here are a protocol error. */
    fun receive(): Message {
        while (true) {
            when (val f = reader.readOrThrow()) {
                is Frame.Control -> {
                    val m = MessageCodec.decode(f.json)
                    if (m is Ping) { send(Pong(m.t)); continue }
                    if (m is Pong) continue
                    if (m is ErrorMessage) throw ProtocolException(m.code, m.message)
                    return m
                }
                is Frame.Data -> throw ProtocolException(ErrorCodes.BAD_FRAME, "unexpected data frame")
            }
        }
    }

    inline fun <reified T : Message> expect(): T {
        val m = receive()
        return m as? T ?: throw ProtocolException(ErrorCodes.BAD_FRAME, "expected ${T::class.simpleName}, got ${m::class.simpleName}")
    }

    /** Both sides send hello, then use the highest version both support. */
    fun handshake(me: Hello): Hello {
        send(me)
        val first = reader.readOrThrow()
        val peerHello = (first as? Frame.Control)?.let { MessageCodec.decode(it.json) } as? Hello
            ?: throw ProtocolException(ErrorCodes.BAD_FRAME, "first message must be hello")
        val v = minOf(me.protocol, peerHello.protocol)
        if (v < maxOf(me.minProtocol, peerHello.minProtocol)) {
            runCatching {
                send(ErrorMessage(ErrorCodes.INCOMPATIBLE_VERSION, "supported ${me.minProtocol}..${me.protocol}",
                    (me.minProtocol..me.protocol).toList()))
            }
            close()
            throw ProtocolException(ErrorCodes.INCOMPATIBLE_VERSION,
                "${peerHello.name} speaks protocol ${peerHello.minProtocol}..${peerHello.protocol}, this app ${me.minProtocol}..${me.protocol}")
        }
        peer = peerHello
        version = v
        return peerHello
    }

    fun startPings() {
        pinger = scheduler.scheduleAtFixedRate({
            if (!closed) runCatching { send(Ping()) }.onFailure { close() }
        }, Protocol.PING_INTERVAL_MS, Protocol.PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    fun sendError(code: String, message: String) = runCatching { send(ErrorMessage(code, message)) }

    /**
     * Ends the connection without losing the last messages: half-closes our side, waits briefly for the peer
     * to close (so unread bytes never turn into a TCP reset that discards what we sent), then closes.
     */
    fun closeGracefully(timeoutMs: Int = 2000) {
        if (closed) return
        runCatching { writer.flush() }
        runCatching { socket.shutdownOutput() } // not supported by every TLS provider (Conscrypt): then just drain
        runCatching {
            socket.soTimeout = timeoutMs
            val buf = ByteArray(16 * 1024)
            val ins = socket.getInputStream()
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            while (System.nanoTime() < deadline && ins.read(buf) >= 0) { /* drain */ }
        }
        close()
    }

    override fun close() {
        if (closed) return
        closed = true
        pinger?.cancel(false)
        runCatching { socket.close() }
    }

    companion object {
        val scheduler = Executors.newScheduledThreadPool(1) { r -> Thread(r, "nn-ping").apply { isDaemon = true } }

        fun hello(identity: DeviceIdentity) = Hello(
            protocol = Protocol.VERSION, minProtocol = Protocol.MIN_VERSION, id = identity.id,
            name = identity.name, deviceType = identity.deviceType, appVersion = identity.appVersion,
        )
    }
}
