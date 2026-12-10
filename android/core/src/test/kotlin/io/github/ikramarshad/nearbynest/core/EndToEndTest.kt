package io.github.ikramarshad.nearbynest.core

import io.github.ikramarshad.nearbynest.core.net.*
import io.github.ikramarshad.nearbynest.core.protocol.Hello
import io.github.ikramarshad.nearbynest.core.protocol.Offer
import io.github.ikramarshad.nearbynest.core.protocol.ProtocolException
import io.github.ikramarshad.nearbynest.core.transfer.*
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.test.*

class EndToEndTest {
    private val tmp: Path = Files.createTempDirectory("nn-e2e")

    /** One device: identity, trust store, server and client. */
    inner class Device(name: String, var accept: Boolean = true) : ServerListener {
        val identity = TestIdentity(name)
        val trust = MemoryTrustStore()
        val inbox: Path = Files.createDirectories(tmp.resolve("$name-inbox"))
        val store = FileSystemStore(inbox)
        var shownPin: String? = null
        val received = CopyOnWriteArrayList<String>()
        val texts = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<String>()
        var completed = CountDownLatch(1)
        var failed = CountDownLatch(1)
        val server = NestServer(identity, trust, store, this, 0).start()
        val client = NestClient(identity, trust)

        override fun onPairingRequest(peer: Hello, pin: String): Boolean { shownPin = pin; return true }
        override fun onOffer(peer: TrustedDevice, offer: Offer) = accept
        override fun onText(peer: TrustedDevice, text: String) { texts.add(text) }
        override fun onFileReceived(transferId: String, index: Int, location: String, fileHash: String) { received.add(location) }
        override fun onComplete(transferId: String) { completed.countDown() }
        override fun onFailed(transferId: String, reason: String, resumable: Boolean) { failures.add(reason); failed.countDown() }
    }

    private fun pair(a: Device, b: Device) {
        // The PIN provider runs after b shows its PIN, like a user reading it off the screen.
        val device = a.client.pair("127.0.0.1", b.server.port) { b.shownPin }
        assertEquals(b.identity.id, device.id)
        assertEquals(b.identity.fingerprint, a.trust.byId(b.identity.id)!!.fingerprint)
        assertEquals(a.identity.fingerprint, b.trust.byId(a.identity.id)!!.fingerprint)
    }

    private fun randomFile(rel: String, size: Long, seed: Long = size): Path {
        val p = tmp.resolve("src").resolve(rel)
        Files.createDirectories(p.parent)
        val r = Random(seed)
        val buf = ByteArray(1 shl 20)
        p.outputStream().use { out ->
            var left = size
            while (left > 0) { r.nextBytes(buf); val n = minOf(left, buf.size.toLong()).toInt(); out.write(buf, 0, n); left -= n }
        }
        return p
    }

    private fun sha(p: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        p.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private class Recorder : SendListener {
        val delivered = CopyOnWriteArrayList<Int>()
        var failure: String? = null
        var resumable = false
        var declined: String? = null
        var complete = false
        override fun onFileDelivered(index: Int, fileHash: String) { delivered.add(index) }
        override fun onComplete() { complete = true }
        override fun onFailed(reason: String, resumable: Boolean) { failure = reason; this.resumable = resumable }
        override fun onDeclined(reason: String) { declined = reason }
    }

    @Test fun pairsWithPinAndRejectsWrongPin() {
        val a = Device("a"); val b = Device("b")
        val e = assertFailsWith<PairingException> {
            a.client.pair("127.0.0.1", b.server.port) { if (b.shownPin == "111111") "222222" else "111111" }
        }
        assertEquals(PairingException.WRONG_PIN, e.reason)
        assertNull(a.trust.byId(b.identity.id))
        val pin = b.shownPin
        // Same PIN stays valid for a second try.
        a.client.pair("127.0.0.1", b.server.port) { b.shownPin }
        assertEquals(pin, b.shownPin)
        assertNotNull(b.trust.byId(a.identity.id))
    }

    @Test fun threeWrongPinsInvalidateThePin() {
        val a = Device("a"); val b = Device("b")
        repeat(3) { assertFailsWith<PairingException> { a.client.pair("127.0.0.1", b.server.port) { "abcdef" } } }
        val first = b.shownPin
        a.client.pair("127.0.0.1", b.server.port) { b.shownPin }
        assertNotEquals(first, b.shownPin, "a new PIN must be shown after 3 failures")
    }

    @Test fun userCancelsPinEntry() {
        val a = Device("a"); val b = Device("b")
        val e = assertFailsWith<PairingException> { a.client.pair("127.0.0.1", b.server.port) { null } }
        assertEquals(PairingException.CANCELLED, e.reason)
    }

    @Test fun unpairedDeviceCannotSend() {
        val a = Device("a"); val b = Device("b")
        val e = assertFailsWith<ProtocolException> { a.client.connectTrusted("127.0.0.1", b.server.port, b.identity.id) }
        assertEquals("not_paired", e.code)
        // Even if a trusts b, b does not trust a: the offer is refused.
        a.trust.put(TrustedDevice(b.identity.id, "b", "pc", b.identity.fingerprint))
        val f = randomFile("x.bin", 10)
        val rec = Recorder()
        a.client.newSend("127.0.0.1", b.server.port, b.identity.id, FileSendItem.collect(listOf(f)), rec).run()
        assertNotNull(rec.failure)
        assertTrue(rec.failure!!.contains("not paired"), rec.failure)
        assertTrue(b.inbox.listDirectoryEntries().none { it.isRegularFile() })
    }

    @Test fun sendsFoldersBigFilesAndEmptyFilesExactly() {
        val a = Device("a"); val b = Device("b")
        pair(a, b)
        randomFile("Album/one.jpg", 3_000_001)
        randomFile("Album/sub/two.raw", 37L * 1024 * 1024 + 123)
        randomFile("Album/empty.txt", 0)
        val single = randomFile("notes.txt", 4L * 1024 * 1024)
        Files.createDirectories(b.inbox.resolve("notes.txt").parent)
        Files.writeString(b.inbox.resolve("notes.txt"), "existing")
        val items = FileSendItem.collect(listOf(tmp.resolve("src/Album"), single))
        val rec = Recorder()
        a.client.newSend("127.0.0.1", b.server.port, b.identity.id, items, rec).run()
        assertNull(rec.failure); assertTrue(rec.complete)
        assertEquals(4, rec.delivered.size)
        assertTrue(b.completed.await(5, TimeUnit.SECONDS))
        assertEquals(sha(tmp.resolve("src/Album/sub/two.raw")), sha(b.inbox.resolve("Album/sub/two.raw")))
        assertEquals(sha(tmp.resolve("src/Album/one.jpg")), sha(b.inbox.resolve("Album/one.jpg")))
        assertEquals(0, Files.size(b.inbox.resolve("Album/empty.txt")))
        assertEquals("existing", Files.readString(b.inbox.resolve("notes.txt")))
        assertEquals(sha(single), sha(b.inbox.resolve("notes (1).txt")))
        // Second send of the same folder goes to "Album (1)".
        val rec2 = Recorder()
        a.client.newSend("127.0.0.1", b.server.port, b.identity.id, FileSendItem.collect(listOf(tmp.resolve("src/Album"))), rec2).run()
        assertTrue(rec2.complete)
        assertTrue(Files.exists(b.inbox.resolve("Album (1)/sub/two.raw")))
    }

    @Test fun worksBothWays() {
        val a = Device("phone"); val b = Device("pc")
        pair(a, b)
        val f = randomFile("pic.png", 100_000)
        val r1 = Recorder()
        b.client.newSend("127.0.0.1", a.server.port, a.identity.id, FileSendItem.collect(listOf(f)), r1).run()
        assertTrue(r1.complete, r1.failure)
        assertEquals(sha(f), sha(a.inbox.resolve("pic.png")))
    }

    @Test fun declineIsReported() {
        val a = Device("a"); val b = Device("b", accept = false)
        pair(a, b)
        val rec = Recorder()
        a.client.newSend("127.0.0.1", b.server.port, b.identity.id, FileSendItem.collect(listOf(randomFile("d.bin", 5))), rec).run()
        assertEquals("user", rec.declined)
    }

    @Test fun textSnippet() {
        val a = Device("a"); val b = Device("b")
        pair(a, b)
        assertNull(a.client.sendText("127.0.0.1", b.server.port, b.identity.id, "hello مرحبا"))
        assertEquals(listOf("hello مرحبا"), b.texts)
    }

    @Test fun resumesAfterConnectionLossAndVerifiesExactly() {
        val a = Device("a"); val b = Device("b")
        pair(a, b)
        val f = randomFile("big.bin", 90L * 1024 * 1024 + 5)
        val items = FileSendItem.collect(listOf(f))
        val rec = Recorder()
        val session = a.client.newSend("127.0.0.1", b.server.port, b.identity.id, items, object : SendListener by rec {
            var killed = false
            override fun onProgress(sentBytes: Long, totalBytes: Long) {
                if (!killed && sentBytes > 50L * 1024 * 1024) { killed = true; throw RuntimeException("simulated network drop") }
            }
        })
        session.run()
        assertNotNull(rec.failure)
        assertTrue(rec.resumable, rec.failure)
        assertTrue(b.failed.await(10, TimeUnit.SECONDS))
        assertFalse(Files.exists(b.inbox.resolve("big.bin")), "partial file must not appear as received")

        val rec2 = Recorder()
        var resent = 0L
        val s2 = a.client.newSend("127.0.0.1", b.server.port, b.identity.id, items, object : SendListener by rec2 {
            var start = -1L
            override fun onAccepted(alreadyDeliveredBytes: Long) { start = alreadyDeliveredBytes }
            override fun onProgress(sentBytes: Long, totalBytes: Long) { resent = sentBytes - start }
        }, session.transferId)
        s2.run(resume = true)
        assertTrue(rec2.complete, rec2.failure)
        // How much was verified before the drop depends on socket buffer sizes; at least one block must be kept.
        assertTrue(resent <= Files.size(f) - 4L * 1024 * 1024, "resume should not resend everything: $resent")
        assertEquals(sha(f), sha(b.inbox.resolve("big.bin")))
    }

    @Test fun corruptedBlockOnDiskIsRefetchedOnResume() {
        val a = Device("a"); val b = Device("b")
        pair(a, b)
        val f = randomFile("c.bin", 40L * 1024 * 1024)
        val items = FileSendItem.collect(listOf(f))
        val rec = Recorder()
        val session = a.client.newSend("127.0.0.1", b.server.port, b.identity.id, items, object : SendListener by rec {
            var killed = false
            override fun onProgress(sentBytes: Long, totalBytes: Long) {
                if (!killed && sentBytes > 36L * 1024 * 1024) { killed = true; throw RuntimeException("drop") }
            }
        })
        session.run()
        assertTrue(b.failed.await(10, TimeUnit.SECONDS))
        // Flip bytes in every partial file the receiver kept.
        Files.list(b.inbox.resolve(".nearbynest/partial")).use { s ->
            s.forEach { p -> java.io.RandomAccessFile(p.toFile(), "rw").use { it.seek(10); it.write(byteArrayOf(1, 2, 3, 4)) } }
        }
        val rec2 = Recorder()
        a.client.newSend("127.0.0.1", b.server.port, b.identity.id, items, rec2, session.transferId).run(resume = true)
        assertTrue(rec2.complete, rec2.failure)
        assertEquals(sha(f), sha(b.inbox.resolve("c.bin")))
    }

    @Test fun cancelRemovesPartialFiles() {
        val a = Device("a"); val b = Device("b")
        pair(a, b)
        val f = randomFile("cancel.bin", 64L * 1024 * 1024)
        val rec = Recorder()
        lateinit var s: SendSession
        s = a.client.newSend("127.0.0.1", b.server.port, b.identity.id, FileSendItem.collect(listOf(f)), object : SendListener by rec {
            var done = false
            override fun onProgress(sentBytes: Long, totalBytes: Long) { if (!done && sentBytes > 20L * 1024 * 1024) { done = true; Thread { s.cancel() }.start() } }
        })
        s.run()
        assertEquals("cancelled", rec.failure)
        assertTrue(b.failed.await(10, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertFalse(Files.exists(b.inbox.resolve("cancel.bin")))
        assertEquals(0, Files.list(b.inbox.resolve(".nearbynest/partial")).use { it.count() })
    }

    @Test fun rejectsPathTraversalOffer() {
        val a = Device("a"); val b = Device("b")
        pair(a, b)
        val f = randomFile("evil.bin", 10)
        val evil = object : SendItem by FileSendItem("x", f) { override val path = "../../evil.bin" }
        val rec = Recorder()
        a.client.newSend("127.0.0.1", b.server.port, b.identity.id, listOf(evil), rec).run()
        assertEquals("bad_path", rec.declined)
        assertFalse(Files.exists(tmp.resolve("evil.bin")))
    }
}
