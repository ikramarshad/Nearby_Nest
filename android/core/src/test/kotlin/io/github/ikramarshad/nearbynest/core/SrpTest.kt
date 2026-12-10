package io.github.ikramarshad.nearbynest.core

import io.github.ikramarshad.nearbynest.core.crypto.*
import java.math.BigInteger
import kotlin.test.*

class SrpTest {
    @Test fun rightPinAgrees() {
        val server = SrpServer("123456")
        val client = SrpClient("123456")
        val m1 = client.respond(server.salt, server.B)
        val m2 = server.verify(client.A, m1)
        client.checkServer(m2)
        assertContentEquals(server.sessionKey, client.sessionKey)
    }

    @Test fun wrongPinFails() {
        val server = SrpServer("123456")
        val client = SrpClient("123457")
        val m1 = client.respond(server.salt, server.B)
        assertFailsWith<SrpException> { server.verify(client.A, m1) }
    }

    @Test fun rejectsZeroPublicValues() {
        val server = SrpServer("1")
        assertFailsWith<SrpException> { server.verify(BigInteger.ZERO, ByteArray(32)) }
        assertFailsWith<SrpException> { server.verify(Srp6a.N, ByteArray(32)) }
        assertFailsWith<SrpException> { SrpClient("1").respond(ByteArray(16), Srp6a.N) }
    }

    @Test fun confirmDependsOnRoleAndCertificates() {
        val k = ByteArray(32) { it.toByte() }
        val a = Srp6a.confirm(k, "S", "aa", "bb")
        assertFalse(a.contentEquals(Srp6a.confirm(k, "R", "aa", "bb")))
        assertFalse(a.contentEquals(Srp6a.confirm(k, "S", "aa", "bc")))
    }
}
