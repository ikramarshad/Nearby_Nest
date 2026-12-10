package io.github.ikramarshad.nearbynest.core.transfer

import io.github.ikramarshad.nearbynest.core.crypto.Hex
import io.github.ikramarshad.nearbynest.core.protocol.Protocol
import java.security.MessageDigest

object Blocks {
    fun count(size: Long, blockSize: Int = Protocol.BLOCK_SIZE): Int =
        if (size <= 0) 0 else ((size + blockSize - 1) / blockSize).toInt()

    fun start(block: Int, blockSize: Int = Protocol.BLOCK_SIZE): Long = block.toLong() * blockSize

    fun length(size: Long, block: Int, blockSize: Int = Protocol.BLOCK_SIZE): Int =
        minOf(blockSize.toLong(), size - start(block, blockSize)).toInt()

    /**
     * fileHash = SHA-256( blockHash[0] | blockHash[1] | ... | size as uint64 big-endian ).
     * Every block hash is the SHA-256 of that block's bytes, so equal fileHash means equal bytes.
     */
    fun fileHash(blockHashes: List<ByteArray>, size: Long): String {
        val md = MessageDigest.getInstance("SHA-256")
        blockHashes.forEach { md.update(it) }
        val s = ByteArray(8) { (size ushr (56 - 8 * it)).toByte() }
        md.update(s)
        return Hex.encode(md.digest())
    }

    fun blockHash(buf: ByteArray, off: Int, len: Int): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(buf, off, len)
        return md.digest()
    }

    /** Compresses sorted block numbers into [start, endExclusive] ranges. */
    fun toRanges(blocks: List<Int>): List<List<Int>> {
        val out = ArrayList<List<Int>>()
        var i = 0
        val s = blocks.sorted()
        while (i < s.size) {
            var j = i
            while (j + 1 < s.size && s[j + 1] == s[j] + 1) j++
            out.add(listOf(s[i], s[j] + 1))
            i = j + 1
        }
        return out
    }

    fun fromRanges(ranges: List<List<Int>>, blockCount: Int): List<Int> {
        val out = ArrayList<Int>()
        for (r in ranges) {
            require(r.size == 2 && r[0] >= 0 && r[0] < r[1] && r[1] <= blockCount) { "bad block range $r" }
            for (b in r[0] until r[1]) out.add(b)
        }
        return out
    }
}
