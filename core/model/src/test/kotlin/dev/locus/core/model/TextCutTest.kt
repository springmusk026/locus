package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals

class TextCutTest {
    @Test
    fun `an emoji on the cut is left out whole, and nothing else changes`() {
        val rocket = "\uD83D\uDE80"
        assertEquals("ab", "ab$rocket".takeWhole(3))
        assertEquals("ab$rocket", "ab$rocket".takeWhole(4))
        assertEquals("ab$rocket", "ab${rocket}c".takeWhole(4))
        assertEquals("abc", "abc".takeWhole(5))
        assertEquals("", rocket.takeWhole(1))
        assertEquals("", "abc".takeWhole(0))
        // Half a pair the text itself ends with isn't the cut's doing.
        assertEquals("a\uD83D", "a\uD83D".takeWhole(2))
    }
}
