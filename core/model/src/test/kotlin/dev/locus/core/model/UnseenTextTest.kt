package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UnseenTextTest {
    @Test
    fun `what can't be seen is written out where it stands`() {
        assertEquals("rm a[U+200B]b", UnseenText.written("rm a\u200Bb"))
        assertEquals("a[U+202E]b", UnseenText.written("a\u202Eb"))
        assertEquals("a[U+2028]b", UnseenText.written("a\u2028b"))
        assertEquals("a[U+0007]b", UnseenText.written("a\u0007b"))
        for (hidden in listOf("a\u200Bb", "a\u202Eb", "a\u2028b", "a\u0007b")) assertTrue(UnseenText.isIn(hidden))
    }

    @Test
    fun `lines, tabs and joined pictures stay as they are`() {
        for (plain in listOf("a\nb\tc", "a\r\nb", "\uD83D\uDC68\u200D\uD83D\uDCBB", "العربية")) {
            assertEquals(plain, UnseenText.written(plain))
            assertFalse(UnseenText.isIn(plain), plain)
        }
    }
}
