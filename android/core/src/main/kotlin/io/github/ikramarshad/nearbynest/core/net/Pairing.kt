package io.github.ikramarshad.nearbynest.core.net

import io.github.ikramarshad.nearbynest.core.crypto.Hex
import io.github.ikramarshad.nearbynest.core.crypto.Srp6a
import io.github.ikramarshad.nearbynest.core.crypto.SrpClient
import io.github.ikramarshad.nearbynest.core.crypto.SrpException
import io.github.ikramarshad.nearbynest.core.crypto.SrpServer
import io.github.ikramarshad.nearbynest.core.crypto.constantTimeEquals
import io.github.ikramarshad.nearbynest.core.protocol.PairChallenge
import io.github.ikramarshad.nearbynest.core.protocol.PairProof
import io.github.ikramarshad.nearbynest.core.protocol.PairRequest
import io.github.ikramarshad.nearbynest.core.protocol.PairResult
import io.github.ikramarshad.nearbynest.core.protocol.PairVerify
import io.github.ikramarshad.nearbynest.core.protocol.Protocol
import java.math.BigInteger
import java.security.SecureRandom

class PairingException(val reason: String, message: String) : Exception(message) {
    companion object {
        const val WRONG_PIN = "wrong_pin"
        const val PIN_EXPIRED = "pin_expired"
        const val MITM = "certificate_mismatch"
        const val REFUSED = "refused"
        const val CANCELLED = "cancelled"
    }
}

/**
 * A PIN shown on this device. It stays valid for [Protocol.PIN_TTL_MS] and [Protocol.PIN_MAX_FAILURES]
 * wrong attempts, across connections from the same peer.
 */
class PinState(val peerId: String, val pin: String, private val createdAt: Long = System.currentTimeMillis()) {
    var failures = 0
    fun valid(now: Long = System.currentTimeMillis()) =
        now - createdAt < Protocol.PIN_TTL_MS && failures < Protocol.PIN_MAX_FAILURES

    companion object {
        private val random = SecureRandom()
        fun newPin(): String = String.format(java.util.Locale.ROOT, "%06d", random.nextInt(1_000_000)) // ASCII digits in every locale
    }
}

object Pairing {
    /**
     * Receiver side, after reading pair_request. Runs SRP with the PIN in [pin]
     * and returns the paired device on success.
     */
    fun respond(conn: Connection, me: DeviceIdentity, pin: PinState): TrustedDevice {
        if (!pin.valid()) {
            conn.send(PairResult(false, PairingException.PIN_EXPIRED))
            throw PairingException(PairingException.PIN_EXPIRED, "PIN expired")
        }
        val srp = SrpServer(pin.pin)
        conn.send(PairChallenge(Hex.encode(srp.salt), Hex.encode(Srp6a.bytes(srp.B))))
        val proof = conn.expect<PairProof>()
        val m2 = try {
            srp.verify(BigInteger(1, Hex.decode(proof.a)), Hex.decode(proof.m1))
        } catch (e: SrpException) {
            pin.failures++
            conn.send(PairResult(false, PairingException.WRONG_PIN))
            throw PairingException(PairingException.WRONG_PIN, "wrong PIN")
        }
        val k = srp.sessionKey!!
        val expected = Srp6a.confirm(k, "S", conn.peerFingerprint, me.fingerprint)
        if (!constantTimeEquals(expected, Hex.decode(proof.confirm))) {
            conn.send(PairResult(false, PairingException.MITM))
            throw PairingException(PairingException.MITM, "certificate binding failed")
        }
        conn.send(PairVerify(Hex.encode(m2), Hex.encode(Srp6a.confirm(k, "R", conn.peerFingerprint, me.fingerprint))))
        conn.send(PairResult(true))
        pin.failures = Protocol.PIN_MAX_FAILURES // one PIN pairs once
        val p = conn.peer
        return TrustedDevice(p.id, p.name, p.deviceType, conn.peerFingerprint)
    }

    /**
     * Sender side. [pinProvider] is called once the receiver shows its PIN and blocks until the user
     * types it; it returns null if the user cancels. Returns the paired device on success.
     */
    fun request(conn: Connection, me: DeviceIdentity, pinProvider: () -> String?): TrustedDevice {
        conn.send(PairRequest(me.name))
        val first = conn.receive()
        if (first is PairResult) throw PairingException(first.reason ?: PairingException.REFUSED, "pairing refused: ${first.reason}")
        val ch = first as? PairChallenge ?: throw PairingException(PairingException.REFUSED, "unexpected ${first::class.simpleName}")
        conn.startPings()
        val pin = pinProvider() ?: throw PairingException(PairingException.CANCELLED, "cancelled")
        val srp = SrpClient(pin)
        val m1 = srp.respond(Hex.decode(ch.salt), BigInteger(1, Hex.decode(ch.b)))
        val k = srp.sessionKey
        conn.send(PairProof(Hex.encode(Srp6a.bytes(srp.A)), Hex.encode(m1),
            Hex.encode(Srp6a.confirm(k, "S", me.fingerprint, conn.peerFingerprint))))
        val reply = conn.receive()
        if (reply is PairResult) throw PairingException(reply.reason ?: PairingException.REFUSED, "pairing failed: ${reply.reason}")
        val verify = reply as? PairVerify ?: throw PairingException(PairingException.REFUSED, "unexpected ${reply::class.simpleName}")
        try {
            srp.checkServer(Hex.decode(verify.m2))
        } catch (e: SrpException) {
            throw PairingException(PairingException.MITM, "receiver proof failed")
        }
        val expected = Srp6a.confirm(k, "R", me.fingerprint, conn.peerFingerprint)
        if (!constantTimeEquals(expected, Hex.decode(verify.confirm))) {
            throw PairingException(PairingException.MITM, "certificate binding failed")
        }
        val result = conn.expect<PairResult>()
        if (!result.ok) throw PairingException(result.reason ?: PairingException.REFUSED, "pairing failed")
        val p = conn.peer
        return TrustedDevice(p.id, p.name, p.deviceType, conn.peerFingerprint)
    }
}
