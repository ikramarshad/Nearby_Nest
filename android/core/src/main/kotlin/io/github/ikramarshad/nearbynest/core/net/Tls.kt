package io.github.ikramarshad.nearbynest.core.net

import io.github.ikramarshad.nearbynest.core.crypto.certFingerprint
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * TLS with self-signed certificates. The TLS layer accepts any certificate; trust is decided
 * right after the handshake by comparing the peer's fingerprint with the trust store
 * (or by PIN pairing). No application data is processed before that check.
 */
object Tls {
    private val protocols = arrayOf("TLSv1.3", "TLSv1.2")

    private object AcceptAll : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (chain.isNullOrEmpty()) throw java.security.cert.CertificateException("no client certificate")
        }
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (chain.isNullOrEmpty()) throw java.security.cert.CertificateException("no server certificate")
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    fun context(identity: DeviceIdentity): SSLContext =
        SSLContext.getInstance("TLS").apply { init(identity.keyManagers, arrayOf(AcceptAll), SecureRandom()) }

    private fun enabled(supported: Array<String>) = protocols.filter { it in supported }.toTypedArray()

    fun serverSocket(ctx: SSLContext, port: Int): SSLServerSocket {
        val ss = ctx.serverSocketFactory.createServerSocket() as SSLServerSocket
        ss.reuseAddress = true
        try {
            ss.bind(InetSocketAddress(port))
        } catch (e: java.net.BindException) {
            ss.bind(InetSocketAddress(0))
        }
        ss.needClientAuth = true
        ss.enabledProtocols = enabled(ss.supportedProtocols)
        return ss
    }

    fun connect(ctx: SSLContext, host: String, port: Int, timeoutMs: Int = 5000): SSLSocket {
        val raw = Socket()
        tune(raw)
        raw.connect(InetSocketAddress(host, port), timeoutMs)
        val s = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        s.enabledProtocols = enabled(s.supportedProtocols)
        s.useClientMode = true
        s.soTimeout = io.github.ikramarshad.nearbynest.core.protocol.Protocol.IDLE_TIMEOUT_MS
        s.startHandshake()
        return s
    }

    fun tune(s: Socket) {
        s.tcpNoDelay = false
        s.sendBufferSize = 4 shl 20
        s.receiveBufferSize = 4 shl 20
        s.keepAlive = true
    }

    fun peerFingerprint(s: SSLSocket): String =
        certFingerprint(s.session.peerCertificates.first().encoded)
}
