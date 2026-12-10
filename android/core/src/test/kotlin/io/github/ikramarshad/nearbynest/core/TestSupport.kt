package io.github.ikramarshad.nearbynest.core

import io.github.ikramarshad.nearbynest.core.net.DeviceIdentity
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.UUID
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory

/** Self-signed ECDSA P-256 identity for tests. */
class TestIdentity(override val name: String, override val deviceType: String = "pc") : DeviceIdentity {
    override val id: String = UUID.randomUUID().toString()
    override val appVersion = "test"
    override val keyManagers: Array<KeyManager>
    override val certificateDer: ByteArray

    init {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val subject = X500Name("CN=NearbyNest $id")
        val now = System.currentTimeMillis()
        val holder = JcaX509v3CertificateBuilder(subject, BigInteger.valueOf(now), Date(now - 86_400_000),
            Date(now + 20L * 365 * 86_400_000), subject, kp.public)
            .build(JcaContentSignerBuilder("SHA256withECDSA").build(kp.private))
        val cert = JcaX509CertificateConverter().getCertificate(holder)
        certificateDer = cert.encoded
        val ks = KeyStore.getInstance("PKCS12").apply { load(null) }
        ks.setKeyEntry("id", kp.private, CharArray(0), arrayOf(cert))
        keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(ks, CharArray(0)) }.keyManagers
    }
}
