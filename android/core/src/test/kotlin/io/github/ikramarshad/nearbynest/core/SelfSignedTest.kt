package io.github.ikramarshad.nearbynest.core

import io.github.ikramarshad.nearbynest.core.crypto.SelfSigned
import java.security.KeyStore
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SelfSignedTest {
    @Test
    fun certificateParsesVerifiesAndRoundTripsThroughPkcs12() {
        val keys = SelfSigned.newKeyPair()
        val cert = SelfSigned.certificate(keys, "NearbyNest test-id")
        cert.verify(keys.public)
        cert.checkValidity(Date())
        assertEquals(3, cert.version)
        assertTrue(cert.subjectX500Principal.name.contains("NearbyNest test-id"))
        assertEquals(-1, cert.basicConstraints)

        val ks = KeyStore.getInstance("PKCS12").apply { load(null) }
        ks.setKeyEntry("id", keys.private, CharArray(0), arrayOf(cert))
        val bytes = java.io.ByteArrayOutputStream().also { ks.store(it, "pw".toCharArray()) }.toByteArray()
        val back = KeyStore.getInstance("PKCS12").apply { load(bytes.inputStream(), "pw".toCharArray()) }
        assertEquals(cert, back.getCertificate("id"))
    }

    @Test
    fun yearsAfter2049UseGeneralizedTime() {
        val keys = SelfSigned.newKeyPair()
        val far = Date(4_102_444_800_000L + 86_400_000L * 400) // 2131
        val cert = SelfSigned.certificate(keys, "x", notAfter = far)
        assertEquals(far.time / 1000, cert.notAfter.time / 1000)
    }
}
