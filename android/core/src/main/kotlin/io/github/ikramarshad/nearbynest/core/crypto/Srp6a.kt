package io.github.ikramarshad.nearbynest.core.crypto

import io.github.ikramarshad.nearbynest.core.protocol.Protocol
import java.math.BigInteger
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * SRP-6a (RFC 5054 group 2048, SHA-256, RFC 5054 padding for k and u).
 * M1 = H(H(N) xor H(PAD(g)) | H(I) | s | A | B | K), M2 = H(A | M1 | K), K = H(S).
 * Integers are hashed as minimal unsigned big-endian bytes unless padded.
 * This matches the Python `srp` package with rfc5054_enable(), which the test vectors were made with.
 */
object Srp6a {
    val N = BigInteger(
        "AC6BDB41324A9A9BF166DE5E1389582FAF72B6651987EE07FC3192943DB56050A37329CBB4" +
            "A099ED8193E0757767A13DD52312AB4B03310DCD7F48A9DA04FD50E8083969EDB767B0CF60" +
            "95179A163AB3661A05FBD5FAAAE82918A9962F0B93B855F97993EC975EEAA80D740ADBF4FF" +
            "747359D041D5C33EA71D281E446B14773BCA97B43A23FB801676BD207A436C6481F1D2B907" +
            "8717461A5B9D32E688F87748544523B524B0D57D5EA77A2775D2ECFA032CFBDBF52FB37861" +
            "60279004E57AE6AF874E7303CE53299CCC041C7BC308D82A5698F3A8D0C38271AE35F8E9DB" +
            "FBB694B5C803D89F7AE435DE236D525F54759B65E372FCD68EF20FA7111F9E4AFF73", 16,
    )
    val g: BigInteger = BigInteger.valueOf(2)
    private val width = bytes(N).size
    val k: BigInteger = int(sha256(bytes(N), pad(bytes(g))))

    private val random = SecureRandom()

    fun bytes(x: BigInteger): ByteArray {
        val b = x.toByteArray()
        return if (b.size > 1 && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
    }

    fun int(b: ByteArray) = BigInteger(1, b)

    fun pad(b: ByteArray): ByteArray = if (b.size >= width) b else ByteArray(width - b.size) + b

    fun x(salt: ByteArray, identity: String, password: String): BigInteger =
        int(sha256(salt, sha256("$identity:$password".toByteArray(Charsets.UTF_8))))

    fun u(A: BigInteger, B: BigInteger): BigInteger = int(sha256(pad(bytes(A)), pad(bytes(B))))

    fun m1(identity: String, salt: ByteArray, A: BigInteger, B: BigInteger, K: ByteArray): ByteArray {
        val hN = sha256(bytes(N))
        val hg = sha256(pad(bytes(g)))
        val x = ByteArray(hN.size) { (hN[it].toInt() xor hg[it].toInt()).toByte() }
        return sha256(x, sha256(identity.toByteArray(Charsets.UTF_8)), salt, bytes(A), bytes(B), K)
    }

    fun m2(A: BigInteger, m1: ByteArray, K: ByteArray): ByteArray = sha256(bytes(A), m1, K)

    fun randomSecret(): ByteArray = ByteArray(32).also { random.nextBytes(it) }
    fun randomSalt(): ByteArray = ByteArray(16).also { random.nextBytes(it) }

    /**
     * Pair confirmation. Binds the SRP session key to the TLS certificates each side actually saw,
     * so a relay that terminates TLS on both sides fails here even if it passes the SRP messages through.
     */
    fun confirm(K: ByteArray, role: String, senderFingerprint: String, receiverFingerprint: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(K, "HmacSHA256"))
        mac.update("${Protocol.PAIR_CONFIRM_LABEL}|$role|$senderFingerprint|$receiverFingerprint".toByteArray(Charsets.UTF_8))
        return mac.doFinal()
    }
}

class SrpException(message: String) : Exception(message)

/** The side that shows the PIN (receiver of the pairing request). */
class SrpServer(
    pin: String,
    val salt: ByteArray = Srp6a.randomSalt(),
    secret: ByteArray = Srp6a.randomSecret(),
    private val identity: String = Protocol.SRP_IDENTITY,
) {
    private val b = Srp6a.int(secret)
    private val v = Srp6a.g.modPow(Srp6a.x(salt, identity, pin), Srp6a.N)
    val B: BigInteger = Srp6a.k.multiply(v).add(Srp6a.g.modPow(b, Srp6a.N)).mod(Srp6a.N)

    var sessionKey: ByteArray? = null
        private set

    /** Checks the client's proof. Returns M2 on success, throws on a wrong PIN. */
    fun verify(A: BigInteger, m1: ByteArray): ByteArray {
        if (A.mod(Srp6a.N).signum() == 0) throw SrpException("bad A")
        val u = Srp6a.u(A, B)
        val S = A.multiply(v.modPow(u, Srp6a.N)).modPow(b, Srp6a.N)
        val K = sha256(Srp6a.bytes(S))
        val expected = Srp6a.m1(identity, salt, A, B, K)
        if (!constantTimeEquals(expected, m1)) throw SrpException("wrong PIN")
        sessionKey = K
        return Srp6a.m2(A, m1, K)
    }
}

/** The side that types the PIN (sender of the pairing request). */
class SrpClient(
    private val pin: String,
    secret: ByteArray = Srp6a.randomSecret(),
    private val identity: String = Protocol.SRP_IDENTITY,
) {
    private val a = Srp6a.int(secret)
    val A: BigInteger = Srp6a.g.modPow(a, Srp6a.N)
    lateinit var sessionKey: ByteArray
        private set
    lateinit var m1: ByteArray
        private set

    fun respond(salt: ByteArray, B: BigInteger): ByteArray {
        if (B.mod(Srp6a.N).signum() == 0) throw SrpException("bad B")
        val u = Srp6a.u(A, B)
        if (u.signum() == 0) throw SrpException("bad u")
        val x = Srp6a.x(salt, identity, pin)
        val base = B.subtract(Srp6a.k.multiply(Srp6a.g.modPow(x, Srp6a.N))).mod(Srp6a.N)
        val S = base.modPow(a.add(u.multiply(x)), Srp6a.N)
        sessionKey = sha256(Srp6a.bytes(S))
        m1 = Srp6a.m1(identity, salt, A, B, sessionKey)
        return m1
    }

    fun checkServer(m2: ByteArray) {
        if (!constantTimeEquals(Srp6a.m2(A, m1, sessionKey), m2)) throw SrpException("server proof failed")
    }
}
