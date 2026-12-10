package io.github.ikramarshad.nearbynest.core.discovery

import io.github.ikramarshad.nearbynest.core.protocol.Protocol
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/** A device seen on the network. */
data class NearbyDevice(
    val id: String,
    val name: String,
    val deviceType: String,
    val host: String,
    val port: Int,
    /** First 16 hex chars of the certificate fingerprint, for showing "trusted" before connecting. */
    val fingerprintPrefix: String,
    val protocol: Int,
    val lastSeen: Long,
)

/** UDP beacon, one JSON object per datagram. */
@Serializable
data class Beacon(
    val nn: Int = 1,
    val id: String,
    val name: String,
    val t: String,
    val port: Int,
    val fp: String,
    val v: Int = Protocol.VERSION,
    /** True for a query that asks everyone to answer now. */
    val q: Boolean = false,
) {
    fun encode(): ByteArray = json.encodeToString(serializer(), this).toByteArray(Charsets.UTF_8)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun decode(b: ByteArray, len: Int): Beacon? = runCatching {
            json.decodeFromString(serializer(), String(b, 0, len, Charsets.UTF_8)).takeIf { it.nn == 1 }
        }.getOrNull()

        /** mDNS TXT record keys. */
        fun txt(id: String, deviceType: String, fp: String) =
            mapOf("id" to id, "v" to Protocol.VERSION.toString(), "t" to deviceType, "fp" to fp.take(16))
    }
}

/** Keeps the list of nearby devices from any source and expires stale entries. */
class DeviceTable(private val expiryMs: Long = 6_500) {
    private val map = ConcurrentHashMap<String, NearbyDevice>()

    fun seen(d: NearbyDevice): Boolean = map.put(d.id, d)?.let { it.host != d.host || it.port != d.port || it.name != d.name } ?: true

    fun remove(id: String) = map.remove(id) != null

    /** Drops expired devices. Returns true if the list changed. */
    fun expire(now: Long = System.currentTimeMillis()): Boolean = map.values.removeIf { now - it.lastSeen > expiryMs }

    fun list(): List<NearbyDevice> = map.values.sortedBy { it.name.lowercase() }
}

/**
 * UDP broadcast discovery, the fallback next to mDNS. While running it announces this device
 * every 2 s and reports beacons from others. Run only while the device list is on screen.
 */
class UdpDiscovery(
    private val me: Beacon,
    private val onDevice: (NearbyDevice) -> Unit,
    private val port: Int = Protocol.BEACON_PORT,
) : Closeable {
    @Volatile private var running = false
    private var socket: DatagramSocket? = null
    private var threads = emptyList<Thread>()

    fun start() {
        if (running) return
        running = true
        val s = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            soTimeout = 1000
            bind(InetSocketAddress(port))
        }
        socket = s
        val rx = Thread({
            val buf = ByteArray(2048)
            while (running) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (e: SocketTimeoutException) { continue } catch (e: Exception) { break }
                val b = Beacon.decode(p.data, p.length) ?: continue
                if (b.id == me.id) continue
                onDevice(NearbyDevice(b.id, b.name, b.t, p.address.hostAddress ?: continue, b.port, b.fp, b.v, System.currentTimeMillis()))
                if (b.q) send(me.copy(q = false))
            }
        }, "nn-udp-rx").apply { isDaemon = true }
        val tx = Thread({
            var first = true
            while (running) {
                send(me.copy(q = first))
                first = false
                try { Thread.sleep(2000) } catch (e: InterruptedException) { break }
            }
        }, "nn-udp-tx").apply { isDaemon = true }
        threads = listOf(rx, tx)
        threads.forEach { it.start() }
    }

    private fun send(b: Beacon) {
        val s = socket ?: return
        val data = b.encode()
        for (addr in broadcastAddresses()) {
            runCatching { s.send(DatagramPacket(data, data.size, addr, port)) }
        }
    }

    override fun close() {
        running = false
        runCatching { socket?.close() }
        threads.forEach { it.interrupt() }
    }

    companion object {
        fun broadcastAddresses(): List<InetAddress> {
            val out = LinkedHashSet<InetAddress>()
            out.add(InetAddress.getByName("255.255.255.255"))
            runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.interfaceAddresses }
                    .mapNotNull { it.broadcast }
                    .forEach { out.add(it) }
            }
            return out.toList()
        }
    }
}
