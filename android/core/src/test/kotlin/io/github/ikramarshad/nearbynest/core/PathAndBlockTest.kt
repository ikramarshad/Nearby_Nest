package io.github.ikramarshad.nearbynest.core

import io.github.ikramarshad.nearbynest.core.transfer.*
import kotlin.test.*

class PathAndBlockTest {
    @Test fun keepsNormalPaths() {
        assertEquals(listOf("Photos", "2026", "a b.jpg"), PathRules.sanitize("Photos/2026/a b.jpg"))
        assertEquals(listOf("ملف.txt"), PathRules.sanitize("ملف.txt"))
    }

    @Test fun rejectsEscapes() {
        listOf("", "/etc/passwd", "../x", "a/../../x", "a//b", "./a", "C:/x", "a/\u0001b", "a/").forEach {
            assertNull(PathRules.sanitize(it), it)
        }
    }

    @Test fun fixesWindowsProblems() {
        assertEquals(listOf("a_b_.txt"), PathRules.sanitize("a:b?.txt"))
        assertEquals(listOf("_CON.txt"), PathRules.sanitize("CON.txt"))
        assertEquals(listOf("_nul"), PathRules.sanitize("nul"))
        assertEquals(listOf("name"), PathRules.sanitize("name. . "))
        assertEquals(listOf("a_b"), PathRules.sanitize("a\\b"))
    }

    @Test fun neverOverwritesNames() {
        val existing = setOf("a.txt", "a (1).txt", "folder", ".env")
        assertEquals("a (2).txt", PathRules.unique("a.txt") { it in existing })
        assertEquals("folder (1)", PathRules.unique("folder") { it in existing })
        assertEquals(".env (1)", PathRules.unique(".env") { it in existing })
        assertEquals("b.txt", PathRules.unique("b.txt") { it in existing })
    }

    @Test fun blockMath() {
        val bs = 4 shl 20
        assertEquals(0, Blocks.count(0))
        assertEquals(1, Blocks.count(1))
        assertEquals(1, Blocks.count(bs.toLong()))
        assertEquals(2, Blocks.count(bs + 1L))
        assertEquals(1, Blocks.length(bs + 1L, 1))
        val big = 5L * 1024 * 1024 * 1024 + 7
        assertEquals(1281, Blocks.count(big))
        assertEquals(7, Blocks.length(big, 1280))
        assertEquals(5L * 1024 * 1024 * 1024, Blocks.start(1280))
    }

    @Test fun ranges() {
        assertEquals(listOf(listOf(0, 3), listOf(5, 6), listOf(8, 10)), Blocks.toRanges(listOf(9, 0, 1, 2, 5, 8)))
        assertEquals(listOf(0, 1, 2, 5), Blocks.fromRanges(listOf(listOf(0, 3), listOf(5, 6)), 6))
        assertFailsWith<IllegalArgumentException> { Blocks.fromRanges(listOf(listOf(0, 7)), 6) }
        assertFailsWith<IllegalArgumentException> { Blocks.fromRanges(listOf(listOf(3, 3)), 6) }
    }

    @Test fun fileHashOfEmptyFileIsHashOfSize() {
        assertEquals("af5570f5a1810b7af78caf4bc70a660f0df51e42baf91d4de5b2328de0e83dfc", Blocks.fileHash(emptyList(), 0))
    }
}
