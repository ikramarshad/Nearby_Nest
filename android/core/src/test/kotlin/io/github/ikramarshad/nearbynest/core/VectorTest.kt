package io.github.ikramarshad.nearbynest.core

import io.github.ikramarshad.nearbynest.core.crypto.*
import io.github.ikramarshad.nearbynest.core.protocol.*
import io.github.ikramarshad.nearbynest.core.transfer.*
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import kotlin.test.*

/** Checks this implementation against docs/test-vectors, which the .NET implementation also uses. */
class VectorTest {
    private val dir = File(System.getProperty("nn.vectors") ?: "../../docs/test-vectors")
    private fun load(name: String) = Json.parseToJsonElement(File(dir, name).readText()).jsonObject
    private val JsonElement.s get() = jsonPrimitive.content

    @Test fun srp() {
        for (c in load("srp.json")["cases"]!!.jsonArray.map { it.jsonObject }) {
            val pin = c["pin"]!!.s
            val salt = Hex.decode(c["salt"]!!.s)
            val server = SrpServer(pin, salt, Hex.decode(c["b"]!!.s))
            val client = SrpClient(pin, Hex.decode(c["a"]!!.s))
            assertEquals(c["A"]!!.s, Hex.encode(Srp6a.bytes(client.A)))
            assertEquals(c["B"]!!.s, Hex.encode(Srp6a.bytes(server.B)))
            val m1 = client.respond(salt, server.B)
            assertEquals(c["M1"]!!.s, Hex.encode(m1))
            assertEquals(c["K"]!!.s, Hex.encode(client.sessionKey))
            val m2 = server.verify(BigInteger(1, Hex.decode(c["A"]!!.s)), m1)
            assertEquals(c["M2"]!!.s, Hex.encode(m2))
            val k = client.sessionKey
            assertEquals(c["confirmS"]!!.s, Hex.encode(Srp6a.confirm(k, "S", c["senderFingerprint"]!!.s, c["receiverFingerprint"]!!.s)))
            assertEquals(c["confirmR"]!!.s, Hex.encode(Srp6a.confirm(k, "R", c["senderFingerprint"]!!.s, c["receiverFingerprint"]!!.s)))
        }
    }

    @Test fun fileHashes() {
        val v = load("protocol.json")
        val bs = v["blockSize"]!!.jsonPrimitive.int
        for (c in v["fileHash"]!!.jsonArray.map { it.jsonObject }) {
            val size = c["size"]!!.jsonPrimitive.long.toInt()
            val data = ByteArray(size) { (it % 251).toByte() }
            val hashes = (0 until Blocks.count(size.toLong(), bs)).map { b ->
                Blocks.blockHash(data, Blocks.start(b, bs).toInt(), Blocks.length(size.toLong(), b, bs))
            }
            assertEquals(c["blockHashes"]!!.jsonArray.map { it.s }, hashes.map { Hex.encode(it) })
            assertEquals(c["fileHash"]!!.s, Blocks.fileHash(hashes, size.toLong()))
        }
    }

    @Test fun paths() {
        for (c in load("protocol.json")["paths"]!!.jsonArray.map { it.jsonObject }) {
            val expected = (c["output"] as? JsonArray)?.map { it.s }
            assertEquals(expected, PathRules.sanitize(c["input"]!!.s), c["input"]!!.s)
        }
        for (c in load("protocol.json")["unique"]!!.jsonArray.map { it.jsonObject }) {
            val existing = c["existing"]!!.jsonArray.map { it.s }.toSet()
            assertEquals(c["result"]!!.s, PathRules.unique(c["name"]!!.s) { it in existing })
        }
    }

    @Test fun frames() {
        for (c in load("protocol.json")["frames"]!!.jsonArray.map { it.jsonObject }) {
            val bytes = Hex.decode(c["hex"]!!.s)
            val out = ByteArrayOutputStream()
            when (val f = FrameReader(ByteArrayInputStream(bytes)).read()!!) {
                is Frame.Data -> {
                    assertEquals(c["fileIndex"]!!.jsonPrimitive.int, f.fileIndex)
                    assertEquals(c["offset"]!!.jsonPrimitive.long, f.offset)
                    val d = f.buffer.copyOf(f.length)
                    assertEquals(c["data"]!!.s, Hex.encode(d))
                    FrameWriter(out).apply { writeData(f.fileIndex, f.offset, d, 0, d.size); flush() }
                }
                is Frame.Control -> {
                    assertEquals(c["json"]!!.s, f.json)
                    FrameWriter(out).writeControl(f.json)
                }
            }
            assertEquals(c["hex"]!!.s, Hex.encode(out.toByteArray()))
        }
    }

    @Test fun messagesDecodeAndRoundTrip() {
        for (m in load("protocol.json")["messages"]!!.jsonArray) {
            val decoded = MessageCodec.decode(m.toString())
            val again = MessageCodec.decode(MessageCodec.encode(decoded))
            assertEquals(decoded, again)
            // Every field in the vector survives a round trip.
            val reencoded = Json.parseToJsonElement(MessageCodec.encode(decoded)).jsonObject
            for ((k, v) in m.jsonObject) assertEquals(v, reencoded[k], "$k in $m")
        }
    }
}
