package io.github.ikramarshad.nearbynest.core.net

import io.github.ikramarshad.nearbynest.core.protocol.ErrorCodes
import io.github.ikramarshad.nearbynest.core.protocol.ProtocolException
import io.github.ikramarshad.nearbynest.core.protocol.Unpair
import io.github.ikramarshad.nearbynest.core.transfer.SendItem
import io.github.ikramarshad.nearbynest.core.transfer.SendListener
import io.github.ikramarshad.nearbynest.core.transfer.SendSession

/** Outgoing side: pairing, sending files and text, unpairing. */
class NestClient(private val identity: DeviceIdentity, private val trust: TrustStore) {
    private val ctx = Tls.context(identity)

    /** Connects and exchanges hello. No trust decision yet. */
    fun connect(host: String, port: Int): Connection {
        val s = Tls.connect(ctx, host, port)
        val c = Connection(s, Tls.peerFingerprint(s))
        try {
            c.handshake(Connection.hello(identity))
        } catch (e: Exception) {
            c.close(); throw e
        }
        return c
    }

    /** Connects and requires that the peer is the paired device [deviceId]. */
    fun connectTrusted(host: String, port: Int, deviceId: String): Connection {
        val c = connect(host, port)
        val known = trust.byId(deviceId)
        when {
            known == null || c.peer.id != deviceId -> { c.close(); throw ProtocolException(ErrorCodes.NOT_PAIRED, "not paired") }
            known.fingerprint != c.peerFingerprint -> {
                c.close()
                throw ProtocolException(ErrorCodes.IDENTITY_CHANGED, "${known.name} has a new identity; unpair and pair again")
            }
        }
        return c
    }

    /** Pairs with the device at host:port. [pinProvider] blocks until the user types the PIN shown on it. */
    fun pair(host: String, port: Int, pinProvider: () -> String?): TrustedDevice {
        connect(host, port).use { c ->
            val device = Pairing.request(c, identity, pinProvider)
            trust.put(device)
            return device
        }
    }

    fun newSend(host: String, port: Int, deviceId: String, items: List<SendItem>, listener: SendListener,
                transferId: String? = null): SendSession {
        val connector = { connectTrusted(host, port, deviceId) }
        return if (transferId == null) SendSession(items, connector, listener)
        else SendSession(items, connector, listener, transferId)
    }

    /** Returns null if the text was accepted, or the decline reason. */
    fun sendText(host: String, port: Int, deviceId: String, text: String): String? =
        SendSession.sendText(connectTrusted(host, port, deviceId), text)

    /** Forgets the device locally and tells it, if reachable. */
    fun unpair(deviceId: String, host: String?, port: Int?) {
        if (host != null && port != null) {
            runCatching { connectTrusted(host, port, deviceId).use { it.send(Unpair(identity.id)) } }
        }
        trust.remove(deviceId)
    }
}
