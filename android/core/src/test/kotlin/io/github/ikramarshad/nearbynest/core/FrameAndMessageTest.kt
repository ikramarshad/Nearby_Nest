package io.github.ikramarshad.nearbynest.core

import io.github.ikramarshad.nearbynest.core.protocol.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.*

class FrameAndMessageTest {
    @Test fun controlFrameRoundTrip() {
        val out = ByteArrayOutputStream()
        FrameWriter(out).send(Hello(1, 1, "id", "Phone", "phone", "1.0"))
        val bytes = out.toByteArray()
        assertEquals(0x01, bytes[0].toInt())
        val f = FrameReader(ByteArrayInputStream(bytes)).read() as Frame.Control
        assertEquals(Hello(1, 1, "id", "Phone", "phone", "1.0"), MessageCodec.decode(f.json))
    }

    @Test fun dataFrameHeaderIsBigEndian() {
        val out = ByteArrayOutputStream()
        FrameWriter(out).writeData(3, 5_000_000_000L, byteArrayOf(9, 8, 7), 0, 3)
        val b = out.toByteArray()
        assertEquals(1 + 4 + 12 + 3, b.size)
        assertContentEquals(byteArrayOf(2, 0, 0, 0, 15, 0, 0, 0, 3, 0, 0, 0, 1, 0x2A, 0x05, 0xF2.toByte(), 0, 9, 8, 7), b)
        val f = FrameReader(ByteArrayInputStream(b)).read() as Frame.Data
        assertEquals(3, f.fileIndex); assertEquals(5_000_000_000L, f.offset); assertEquals(3, f.length)
    }

    @Test fun cleanEndOfStreamReturnsNull() {
        assertNull(FrameReader(ByteArrayInputStream(ByteArray(0))).read())
    }

    @Test fun rejectsUnknownFrameTypeAndOversize() {
        assertFailsWith<ProtocolException> { FrameReader(ByteArrayInputStream(byteArrayOf(7, 0, 0, 0, 0))).read() }
        assertFailsWith<ProtocolException> { FrameReader(ByteArrayInputStream(byteArrayOf(1, 0x7F, 0, 0, 0))).read() }
        assertFailsWith<ProtocolException> { FrameReader(ByteArrayInputStream(byteArrayOf(2, 0, 0, 0, 4))).read() }
    }

    @Test fun unknownFieldsAreIgnoredAndTypeIsRequired() {
        val m = MessageCodec.decode("""{"type":"ping","future":"x"}""")
        assertTrue(m is Ping)
        assertFailsWith<ProtocolException> { MessageCodec.decode("""{"code":"x"}""") }
        assertFailsWith<ProtocolException> { MessageCodec.decode("""{"type":"no_such"}""") }
    }

    @Test fun largeSizesSurviveJson() {
        val o = Offer("t", Offer.KIND_FILES, listOf(OfferItem(0, "a.bin", 6_000_000_000L, 1)), 6_000_000_000L, 1)
        assertEquals(o, MessageCodec.decode(MessageCodec.encode(o)))
    }
}
