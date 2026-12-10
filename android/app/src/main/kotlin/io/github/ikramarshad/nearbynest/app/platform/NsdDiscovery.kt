package io.github.ikramarshad.nearbynest.app.platform

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import io.github.ikramarshad.nearbynest.core.discovery.Beacon
import io.github.ikramarshad.nearbynest.core.discovery.NearbyDevice
import io.github.ikramarshad.nearbynest.core.protocol.Protocol
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

/**
 * mDNS through Android's NsdManager: registers this device (works without a multicast lock; the system
 * responds) and browses for others while the device list is visible.
 */
class NsdDiscovery(context: Context, private val ownId: String, private val onDevice: (NearbyDevice) -> Unit) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val type = Protocol.SERVICE_TYPE + "."
    private var registration: NsdManager.RegistrationListener? = null
    private var browse: NsdManager.DiscoveryListener? = null
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "nn-nsd").apply { isDaemon = true } }
    // Before Android 14 only one resolve may run at a time.
    private val pending = ConcurrentLinkedQueue<NsdServiceInfo>()
    @Volatile private var resolving = false
    private val known = HashMap<String, NearbyDevice>()

    fun register(name: String, id: String, deviceType: String, fingerprint: String, port: Int) {
        unregister()
        val info = NsdServiceInfo().apply {
            serviceName = name.take(60)
            serviceType = type
            setPort(port)
            Beacon.txt(id, deviceType, fingerprint).forEach { (k, v) -> setAttribute(k, v) }
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
        }
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l); registration = l }
    }

    fun unregister() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
    }

    fun startBrowsing() {
        if (browse != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) { browse = null }
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) { pending.add(info); next() }
            override fun onServiceLost(info: NsdServiceInfo) {
                synchronized(known) { known.values.removeAll { it.name == info.serviceName } }
            }
        }
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l); browse = l }
    }

    fun stopBrowsing() {
        browse?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        browse = null
        pending.clear()
    }

    /** Resolved devices are re-reported every few seconds so they don't expire while still advertised. */
    fun refresh() {
        val now = System.currentTimeMillis()
        synchronized(known) { known.values.toList() }.forEach { onDevice(it.copy(lastSeen = now)) }
    }

    fun forget() = synchronized(known) { known.clear() }

    @Suppress("DEPRECATION")
    private fun next() {
        if (resolving) return
        val info = pending.poll() ?: return
        resolving = true
        val l = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) { resolving = false; next() }
            override fun onServiceResolved(info: NsdServiceInfo) {
                resolving = false
                handle(info)
                next()
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) nsd.resolveService(info, executor, l) else nsd.resolveService(info, l)
        }.onFailure { resolving = false }
    }

    @Suppress("DEPRECATION")
    private fun handle(info: NsdServiceInfo) {
        val attrs = info.attributes.mapValues { (_, v) -> v?.toString(Charsets.UTF_8) ?: "" }
        val id = attrs["id"] ?: return
        if (id == ownId) return
        val host = (if (Build.VERSION.SDK_INT >= 34) info.hostAddresses.firstOrNull { it is java.net.Inet4Address } ?: info.hostAddresses.firstOrNull() else info.host)
            ?.hostAddress ?: return
        val d = NearbyDevice(id, info.serviceName, attrs["t"] ?: "phone", host, info.port, attrs["fp"] ?: "",
            attrs["v"]?.toIntOrNull() ?: 1, System.currentTimeMillis())
        synchronized(known) { known[id] = d }
        onDevice(d)
    }
}
