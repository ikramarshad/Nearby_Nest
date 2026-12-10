package io.github.ikramarshad.nearbynest.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatTest {
    @Test fun bytes() {
        assertEquals("0 B", Format.bytes(0))
        assertEquals("1.0 KB", Format.bytes(1024))
        assertEquals("4.0 GB", Format.bytes(4L shl 30))
        assertEquals("150 MB", Format.bytes(150L shl 20))
    }

    @Test fun describe() {
        assertEquals("a.jpg · 10 B", Format.describe(listOf("a.jpg"), 10))
        assertEquals("Trip · 3 files · 1.0 KB", Format.describe(listOf("Trip/a", "Trip/b", "Trip/c/d"), 1024))
        assertEquals("a and 1 more · 2 files · 2 B", Format.describe(listOf("a", "b"), 2))
    }

    @Test fun eta() {
        assertEquals("", Format.eta(0.5))
        assertEquals("42 s left", Format.eta(42.0))
        assertEquals("2 min 5 s left", Format.eta(125.0))
        assertEquals("1 h 1 min left", Format.eta(3660.0))
    }

    @Test fun deviceState() {
        val trusted = io.github.ikramarshad.nearbynest.core.net.TrustedDevice("x", "PC", "pc", "abcdef0123456789" + "0".repeat(48))
        val seen = io.github.ikramarshad.nearbynest.core.discovery.NearbyDevice("x", "PC", "pc", "10.0.0.2", 47800, "abcdef0123456789", 1, 0)
        assertTrue(DeviceUi("x", seen, trusted).canSend)
        assertTrue(DeviceUi("x", seen.copy(fingerprintPrefix = "ffffffffffffffff"), trusted).identityChanged)
        assertFalse(DeviceUi("x", null, trusted).canSend)
    }
}
