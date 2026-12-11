package io.github.ikramarshad.nearbynest.app

import io.github.ikramarshad.nearbynest.app.platform.JsonTrustStore
import io.github.ikramarshad.nearbynest.core.net.TrustedDevice
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrustStoreTest {
    private fun device(id: String) = TrustedDevice(id, "Device $id", "pc", "ab".repeat(32), pairedAt = 1)

    @Test
    fun lastSeenSurvivesReload() {
        val file = File(createTempDirectory().toFile(), "trusted.json")
        val store = JsonTrustStore(file)
        store.put(device("a")); store.put(device("b"))
        store.touch(listOf("a"), now = 5_000_000)
        assertEquals(5_000_000, store.lastSeen.value["a"])
        assertNull(store.lastSeen.value["b"])
        store.flush()
        val again = JsonTrustStore(file)
        assertEquals(5_000_000, again.lastSeen.value["a"])
    }

    @Test
    fun removeAllForgetsDevicesAndTheirLastSeen() {
        val file = File(createTempDirectory().toFile(), "trusted.json")
        val store = JsonTrustStore(file)
        listOf("a", "b", "c").forEach { store.put(device(it)) }
        store.touch(listOf("a", "b"), now = 9_000_000)
        store.removeAll(listOf("a", "c"))
        assertEquals(listOf("b"), store.all().map { it.id })
        assertNull(store.lastSeen.value["a"])
        assertEquals(listOf("b"), JsonTrustStore(file).all().map { it.id })
    }
}
