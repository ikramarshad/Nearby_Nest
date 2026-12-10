package io.github.ikramarshad.nearbynest.cli

import io.github.ikramarshad.nearbynest.core.net.*
import io.github.ikramarshad.nearbynest.core.protocol.Hello
import io.github.ikramarshad.nearbynest.core.protocol.Offer
import io.github.ikramarshad.nearbynest.core.transfer.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.UUID
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import kotlin.system.exitProcess

/**
 * Command-line peer used by the cross-language interop tests (tools/interop).
 * It speaks the same protocol as the Android app, from a desktop JVM.
 */
class CliIdentity(override val id: String, override val name: String, ks: KeyStore) : DeviceIdentity {
    override val deviceType = "phone"
    override val appVersion = "cli"
    override val keyManagers: Array<KeyManager> =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, PASS) }.keyManagers
    override val certificateDer: ByteArray = (ks.getCertificate("id") as X509Certificate).encoded

    companion object {
        private val PASS = "nearbynest".toCharArray()

        fun loadOrCreate(dir: Path, name: String): CliIdentity {
            Files.createDirectories(dir)
            val p12 = dir.resolve("identity.p12")
            val idFile = dir.resolve("identity.id")
            val ks = KeyStore.getInstance("PKCS12")
            if (Files.exists(p12)) {
                Files.newInputStream(p12).use { ks.load(it, PASS) }
                return CliIdentity(Files.readString(idFile).trim(), name, ks)
            }
            val id = UUID.randomUUID().toString()
            val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val subject = X500Name("CN=NearbyNest $id")
            val now = System.currentTimeMillis()
            val cert = JcaX509CertificateConverter().getCertificate(
                JcaX509v3CertificateBuilder(subject, BigInteger.valueOf(now), Date(now - 86_400_000), Date(now + 20L * 365 * 86_400_000), subject, kp.public)
                    .build(JcaContentSignerBuilder("SHA256withECDSA").build(kp.private)))
            ks.load(null)
            ks.setKeyEntry("id", kp.private, PASS, arrayOf(cert))
            Files.newOutputStream(p12).use { ks.store(it, PASS) }
            Files.writeString(idFile, id)
            return CliIdentity(id, name, ks)
        }
    }
}

@Serializable
private data class TrustEntry(val id: String, val name: String, val deviceType: String, val fingerprint: String)

class JsonTrustStore(private val file: Path) : TrustStore {
    private val mem = MemoryTrustStore()
    private val json = Json { ignoreUnknownKeys = true }

    init {
        if (Files.exists(file)) json.decodeFromString(ListSerializer(TrustEntry.serializer()), Files.readString(file))
            .forEach { mem.put(TrustedDevice(it.id, it.name, it.deviceType, it.fingerprint)) }
    }

    @Synchronized private fun save() = Files.writeString(file, json.encodeToString(ListSerializer(TrustEntry.serializer()),
        mem.all().map { TrustEntry(it.id, it.name, it.deviceType, it.fingerprint) }))

    override fun byId(id: String) = mem.byId(id)
    override fun put(device: TrustedDevice) { mem.put(device); save() }
    override fun remove(id: String) { mem.remove(id); save() }
    override fun all() = mem.all()
}

private fun out(line: String) = synchronized(System.out) { println(line); System.out.flush() }

fun main(args: Array<String>) {
    if (args.isEmpty()) { System.err.println("usage: serve|pair|send|text --state DIR ..."); exitProcess(2) }
    val cmd = args[0]
    val opts = HashMap<String, String>()
    val rest = ArrayList<String>()
    var i = 1
    while (i < args.size) {
        if (args[i].startsWith("--")) { opts[args[i].removePrefix("--")] = args.getOrElse(i + 1) { "" }; i += 2 } else { rest.add(args[i]); i++ }
    }
    val state = Paths.get(opts["state"] ?: error("--state required"))
    val identity = CliIdentity.loadOrCreate(state, opts["name"] ?: "kotlin-cli")
    val trust = JsonTrustStore(state.resolve("trust.json"))
    when (cmd) {
        "serve" -> {
            val inbox = Paths.get(opts["inbox"] ?: error("--inbox required")).also { Files.createDirectories(it) }
            val server = NestServer(identity, trust, FileSystemStore(inbox), object : ServerListener {
                override fun onPairingRequest(peer: Hello, pin: String): Boolean {
                    Files.writeString(state.resolve("pin.txt"), pin); out("PIN $pin"); return true
                }
                override fun onPaired(device: TrustedDevice) = out("PAIRED ${device.id}")
                override fun onOffer(peer: TrustedDevice, offer: Offer) = true
                override fun onText(peer: TrustedDevice, text: String) = out("TEXT $text")
                override fun onFileReceived(transferId: String, index: Int, location: String, fileHash: String) = out("RECEIVED $fileHash $location")
                override fun onComplete(transferId: String) = out("COMPLETE $transferId")
                override fun onFailed(transferId: String, reason: String, resumable: Boolean) = out("FAILED $transferId resumable=$resumable $reason")
                override fun onError(message: String) = out("ERROR $message")
            }, (opts["port"] ?: "0").toInt()).start()
            out("READY ${server.port} ${identity.id}")
            Thread.sleep(Long.MAX_VALUE)
        }
        "pair" -> {
            val pinFile = Paths.get(opts["pin-file"] ?: error("--pin-file required"))
            val d = NestClient(identity, trust).pair(opts["host"]!!, opts["port"]!!.toInt()) {
                repeat(100) { if (Files.exists(pinFile)) return@pair Files.readString(pinFile).trim(); Thread.sleep(100) }
                null
            }
            out("PAIRED ${d.id}")
        }
        "send" -> {
            val items = FileSendItem.collect(rest.map { Paths.get(it) })
            val dropAfter = opts["drop-after"]?.toLong()
            var ok = false
            val listener = object : SendListener {
                var dropped = false
                override fun onProgress(sentBytes: Long, totalBytes: Long) {
                    if (dropAfter != null && !dropped && sentBytes > dropAfter) { dropped = true; throw java.io.IOException("simulated drop") }
                }
                override fun onFileDelivered(index: Int, fileHash: String) = out("DELIVERED $fileHash ${items[index].path}")
                override fun onComplete() { ok = true; out("COMPLETE") }
                override fun onDeclined(reason: String) = out("DECLINED $reason")
                override fun onFailed(reason: String, resumable: Boolean) = out("FAILED resumable=$resumable $reason")
            }
            val s = NestClient(identity, trust).newSend(opts["host"]!!, opts["port"]!!.toInt(), opts["peer"]!!, items, listener,
                opts["resume"] ?: opts["transfer-id"])
            out("TRANSFER ${s.transferId}")
            s.run(resume = opts.containsKey("resume"))
            exitProcess(if (ok) 0 else 1)
        }
        "text" -> {
            val r = NestClient(identity, trust).sendText(opts["host"]!!, opts["port"]!!.toInt(), opts["peer"]!!, rest.joinToString(" "))
            out(if (r == null) "SENT" else "DECLINED $r")
        }
        else -> { System.err.println("unknown command $cmd"); exitProcess(2) }
    }
    exitProcess(0)
}
