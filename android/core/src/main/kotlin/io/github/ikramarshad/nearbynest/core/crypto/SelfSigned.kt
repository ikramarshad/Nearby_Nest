package io.github.ikramarshad.nearbynest.core.crypto

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Builds a self-signed ECDSA P-256 X.509 v3 certificate with nothing but the JDK (no Bouncy Castle),
 * so it works the same on Android and desktop JVMs. Only the fingerprint matters for trust.
 */
object SelfSigned {
    private val ECDSA_SHA256 = byteArrayOf(0x30, 0x0a, 0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02)
    private val CN_OID = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun certificate(keys: KeyPair, commonName: String, notBefore: Date = Date(System.currentTimeMillis() - 86_400_000L),
                    notAfter: Date = Date(System.currentTimeMillis() + 20L * 365 * 86_400_000L)): X509Certificate {
        val name = seq(set(seq(CN_OID + tlv(0x0c, commonName.toByteArray(Charsets.UTF_8)))))
        val serial = BigInteger(64, SecureRandom()).setBit(62).toByteArray()
        val tbs = seq(
            tlv(0xa0, tlv(0x02, byteArrayOf(2))), // [0] version v3
            tlv(0x02, serial),
            ECDSA_SHA256,
            name,
            seq(time(notBefore), time(notAfter)),
            name,
            keys.public.encoded, // SubjectPublicKeyInfo, already DER
            tlv(0xa3, seq(seq(byteArrayOf(0x06, 0x03, 0x55, 0x1d, 0x13) + tlv(0x04, seq())))), // basicConstraints: not a CA
        )
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(keys.private); update(tbs); sign() }
        val der = seq(tbs, ECDSA_SHA256, tlv(0x03, byteArrayOf(0) + sig))
        return CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
    }

    private fun time(d: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val year = java.util.Calendar.getInstance(utc).apply { time = d }.get(java.util.Calendar.YEAR)
        return if (year in 1950..2049) {
            tlv(0x17, SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }.format(d).toByteArray())
        } else {
            tlv(0x18, SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }.format(d).toByteArray())
        }
    }

    private fun seq(vararg parts: ByteArray) = tlv(0x30, concat(*parts))
    private fun set(vararg parts: ByteArray) = tlv(0x31, concat(*parts))

    private fun concat(vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()

    private fun tlv(tag: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val n = value.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            n < 0x10000 -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xff) }
            else -> { out.write(0x83); out.write(n shr 16); out.write((n shr 8) and 0xff); out.write(n and 0xff) }
        }
        out.write(value)
        return out.toByteArray()
    }
}
