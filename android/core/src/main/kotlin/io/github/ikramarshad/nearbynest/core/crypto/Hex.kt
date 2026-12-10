package io.github.ikramarshad.nearbynest.core.crypto

import java.security.MessageDigest

object Hex {
    private val digits = "0123456789abcdef".toCharArray()

    fun encode(b: ByteArray): String {
        val out = CharArray(b.size * 2)
        for (i in b.indices) {
            val v = b[i].toInt() and 0xFF
            out[2 * i] = digits[v ushr 4]; out[2 * i + 1] = digits[v and 0xF]
        }
        return String(out)
    }

    fun decode(s: String): ByteArray {
        require(s.length % 2 == 0) { "odd hex length" }
        return ByteArray(s.length / 2) { i ->
            ((Character.digit(s[2 * i], 16) shl 4) or Character.digit(s[2 * i + 1], 16)).also {
                require(it >= 0) { "bad hex" }
            }.toByte()
        }
    }
}

fun sha256(vararg parts: ByteArray): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    parts.forEach { md.update(it) }
    return md.digest()
}

/** Constant-time comparison. */
fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

/** SHA-256 of a DER certificate, lowercase hex. This is the value stored when two devices pair. */
fun certFingerprint(der: ByteArray): String = Hex.encode(sha256(der))
