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
                             val autoAccept: Boolean = false, val pairedAt: Long = 0)

    private val json = Json { ignoreUnknownKeys = true }
    private val map = LinkedHashMap<String, TrustedDevice>()
    private val _devices = MutableStateFlow<List<TrustedDevice>>(emptyList())
    val devices: StateFlow<List<TrustedDevice>> = _devices

    init {
        runCatching {
            if (file.exists()) json.decodeFromString(ListSerializer(Entry.serializer()), file.readText()).forEach {
                map[it.id] = TrustedDevice(it.id, it.name, it.deviceType, it.fingerprint, it.autoAccept, it.pairedAt)
            }
        }
        publish()
    }

    @Synchronized override fun byId(id: String) = map[id]
    @Synchronized override fun put(device: TrustedDevice) { map[device.id] = device; save() }
    @Synchronized override fun remove(id: String) { if (map.remove(id) != null) save() }
    @Synchronized override fun all() = map.values.sortedBy { it.name.lowercase() }

    private fun save() {
        val list = map.values.map { Entry(it.id, it.name, it.deviceType, it.fingerprint, it.autoAccept, it.pairedAt) }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.encodeToString(ListSerializer(Entry.serializer()), list))
        tmp.renameTo(file)
        publish()
    }

    private fun publish() { _devices.value = map.values.sortedBy { it.name.lowercase() } }
}
