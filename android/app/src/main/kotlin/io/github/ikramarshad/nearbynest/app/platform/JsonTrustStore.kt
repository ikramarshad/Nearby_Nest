package io.github.ikramarshad.nearbynest.app.platform

import io.github.ikramarshad.nearbynest.core.net.TrustStore
import io.github.ikramarshad.nearbynest.core.net.TrustedDevice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/** Paired devices, saved as JSON in app-private storage. Observable for the UI. */
class JsonTrustStore(private val file: File) : TrustStore {
    @Serializable
    private data class Entry(val id: String, val name: String, val deviceType: String, val fingerprint: String,
                             val autoAccept: Boolean = false, val pairedAt: Long = 0, val lastSeen: Long = 0)

    private val json = Json { ignoreUnknownKeys = true }
    private val map = LinkedHashMap<String, TrustedDevice>()
    private val _devices = MutableStateFlow<List<TrustedDevice>>(emptyList())
    val devices: StateFlow<List<TrustedDevice>> = _devices
    /** When each paired device was last on the network with us (ms since epoch; missing = not since pairing). */
    private val seenAt = HashMap<String, Long>()
    private val _lastSeen = MutableStateFlow<Map<String, Long>>(emptyMap())
    val lastSeen: StateFlow<Map<String, Long>> = _lastSeen
    private var savedSeenAt = 0L
    private var dirty = false

    init {
        runCatching {
            if (file.exists()) json.decodeFromString(ListSerializer(Entry.serializer()), file.readText()).forEach {
                map[it.id] = TrustedDevice(it.id, it.name, it.deviceType, it.fingerprint, it.autoAccept, it.pairedAt)
                if (it.lastSeen > 0) seenAt[it.id] = it.lastSeen
            }
        }
        publish()
    }

    @Synchronized override fun byId(id: String) = map[id]
    @Synchronized override fun put(device: TrustedDevice) { map[device.id] = device; save() }
    @Synchronized override fun remove(id: String) { seenAt.remove(id); if (map.remove(id) != null) save() }

    /** Forgets several devices at once, with one write. */
    @Synchronized fun removeAll(ids: Collection<String>) {
        var changed = false
        ids.forEach { seenAt.remove(it); if (map.remove(it) != null) changed = true }
        if (changed) save()
    }

    /** Records that these paired devices are on the network now. Writes to disk at most once a minute. */
    @Synchronized fun touch(ids: Collection<String>, now: Long = System.currentTimeMillis()) {
        var any = false
        ids.forEach { if (map.containsKey(it)) { seenAt[it] = now; any = true } }
        if (!any) return
        dirty = true
        if (System.currentTimeMillis() - savedSeenAt >= 60_000) save() else publish()
    }

    /** Writes pending last-seen times now, for when the app leaves the screen. */
    @Synchronized fun flush() { if (dirty) save() }
    @Synchronized override fun all() = map.values.sortedBy { it.name.lowercase() }

    private fun save() {
        savedSeenAt = System.currentTimeMillis()
        dirty = false
        val list = map.values.map { Entry(it.id, it.name, it.deviceType, it.fingerprint, it.autoAccept, it.pairedAt, seenAt[it.id] ?: 0) }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.encodeToString(ListSerializer(Entry.serializer()), list))
        tmp.renameTo(file)
        publish()
    }

    private fun publish() {
        _devices.value = map.values.sortedBy { it.name.lowercase() }
        _lastSeen.value = HashMap(seenAt)
    }
}
