package io.github.ikramarshad.nearbynest.core.net

import io.github.ikramarshad.nearbynest.core.protocol.ErrorCodes
import io.github.ikramarshad.nearbynest.core.protocol.Hello
import io.github.ikramarshad.nearbynest.core.protocol.Join
import io.github.ikramarshad.nearbynest.core.protocol.Offer
import io.github.ikramarshad.nearbynest.core.protocol.PairRequest
import io.github.ikramarshad.nearbynest.core.protocol.PairResult
import io.github.ikramarshad.nearbynest.core.protocol.ProtocolException
import io.github.ikramarshad.nearbynest.core.protocol.Resume
import io.github.ikramarshad.nearbynest.core.protocol.Unpair
import io.github.ikramarshad.nearbynest.core.transfer.ReceiveListener
import io.github.ikramarshad.nearbynest.core.transfer.ReceiveSession
import io.github.ikramarshad.nearbynest.core.transfer.ReceiveStore
import io.github.ikramarshad.nearbynest.core.transfer.SessionRegistry
import java.io.Closeable
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

interface ServerListener : ReceiveListener {
    /** An unpaired device asks to pair. Show [pin] and return true, or return false to refuse. */
    fun onPairingRequest(peer: Hello, pin: String): Boolean
    fun onPaired(device: TrustedDevice) {}
    fun onPairingFailed(peer: Hello, reason: String) {}
    fun onUnpairedByPeer(deviceId: String) {}
    fun onError(message: String) {}
}

/** Accepts connections, pairs new devices and receives transfers. */
class NestServer(
    private val identity: DeviceIdentity,
    private val trust: TrustStore,
    private val store: ReceiveStore,
    private val listener: ServerListener,
    requestedPort: Int,
) : Closeable {
    private val ctx = Tls.context(identity)
    private val server: SSLServerSocket = Tls.serverSocket(ctx, requestedPort)
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "nn-server").apply { isDaemon = true } }
    private val registry = SessionRegistry()
    private val pins = ConcurrentHashMap<String, PinState>()
    @Volatile private var running = true

    val port: Int get() = server.localPort

    fun start(): NestServer {
        pool.execute {
            while (running) {
                val s = try { server.accept() as SSLSocket } catch (e: SocketException) { break }
                pool.execute { handle(s) }
            }
        }
        return this
    }

    fun session(transferId: String) = registry.get(transferId)

    private fun handle(socket: SSLSocket) {
        var conn: Connection? = null
        try {
            Tls.tune(socket)
            socket.soTimeout = io.github.ikramarshad.nearbynest.core.protocol.Protocol.IDLE_TIMEOUT_MS
            socket.startHandshake()
            val c = Connection(socket, Tls.peerFingerprint(socket))
            conn = c
            val peer = c.handshake(Connection.hello(identity))
            val known = trust.byId(peer.id)
            val trusted = known?.takeIf { it.fingerprint == c.peerFingerprint }
            when (val first = c.receive()) {
                is PairRequest -> pair(c, peer)
                is Offer -> {
                    trusted ?: return notPaired(c)
                    c.startPings()
                    ReceiveSession.handleOffer(trusted, c, first, store, listener, registry)
                }
                is Resume -> {
                    trusted ?: return notPaired(c)
                    c.startPings()
                    ReceiveSession.handleResume(trusted, c, first.transferId, store, listener, registry)
                }
                is Join -> {
                    trusted ?: return notPaired(c)
                    registry.get(first.transferId)?.addLane(c, first.laneToken)
                }
                is Unpair -> if (trusted != null) {
                    trust.remove(trusted.id)
                    listener.onUnpairedByPeer(trusted.id)
                }
                else -> throw ProtocolException(ErrorCodes.BAD_FRAME, "unexpected ${first::class.simpleName}")
            }
        } catch (e: Exception) {
            if (running) listener.onError("${socket.inetAddress?.hostAddress}: ${e.message}")
        } finally {
            conn?.closeGracefully() ?: runCatching { socket.close() }
        }
    }

    private fun notPaired(c: Connection) {
        c.sendError(ErrorCodes.NOT_PAIRED, "pair with this device first")
    }

    private fun pair(c: Connection, peer: Hello) {
        var state = pins[peer.id]?.takeIf { it.valid() }
        if (state == null) {
            val fresh = PinState(peer.id, PinState.newPin())
            if (!listener.onPairingRequest(peer, fresh.pin)) {
                c.send(PairResult(false, PairingException.REFUSED)); return
            }
            pins[peer.id] = fresh
            state = fresh
        }
        c.startPings()
        try {
            val device = Pairing.respond(c, identity, state)
            pins.remove(peer.id)
            trust.put(device)
            listener.onPaired(device)
        } catch (e: PairingException) {
            if (!state.valid()) pins.remove(peer.id)
            listener.onPairingFailed(peer, e.reason)
        }
    }

    override fun close() {
        running = false
        runCatching { server.close() }
        pool.shutdownNow()
    }
}
