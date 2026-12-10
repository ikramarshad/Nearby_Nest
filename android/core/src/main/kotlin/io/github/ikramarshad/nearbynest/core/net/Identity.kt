package io.github.ikramarshad.nearbynest.core.net

import io.github.ikramarshad.nearbynest.core.crypto.certFingerprint
import javax.net.ssl.KeyManager

/** This device: its ID, display name, and TLS key pair with a self-signed certificate. */
interface DeviceIdentity {
    val id: String
    val name: String
    /** "phone", "tablet" or "pc". */
    val deviceType: String
    val appVersion: String
    val keyManagers: Array<KeyManager>
    val certificateDer: ByteArray
    val fingerprint: String get() = certFingerprint(certificateDer)
}

data class TrustedDevice(
    val id: String,
    val name: String,
    val deviceType: String,
    val fingerprint: String,
    val autoAccept: Boolean = false,
    val pairedAt: Long = System.currentTimeMillis(),
)

/** Devices this device has paired with. */
interface TrustStore {
    fun byId(id: String): TrustedDevice?
    fun put(device: TrustedDevice)
    fun remove(id: String)
    fun all(): List<TrustedDevice>
}

class MemoryTrustStore : TrustStore {
    private val map = java.util.concurrent.ConcurrentHashMap<String, TrustedDevice>()
    override fun byId(id: String) = map[id]
    override fun put(device: TrustedDevice) { map[device.id] = device }
    override fun remove(id: String) { map.remove(id) }
    override fun all() = map.values.toList()
}
