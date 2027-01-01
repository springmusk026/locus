package dev.locus.feature.chat

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** A reply cut for the reader: where a skip goes, and that nothing is lost or said twice in the pieces. */
class SpokenTextTest {
    private val text = SpokenText.of("Title.\n\nOne. Two! Three?\n第一句。第二句。\nLast.", "a secret")

    @Test
    fun `back goes to the paragraph's start, then to the one before, and nowhere from the very start`() {
        assertEquals(4, text.paragraphs)
        // Sentences: 0 Title · 1 One 2 Two 3 Three · 4 5 · 6 Last
        assertEquals(listOf(null, 0, 1, 1, 1, 4, 4), (0..6).map(text::back))
    }

    @Test
    fun `forward goes to the next paragraph, and nowhere from the last`() {
        assertEquals(listOf(1, 4, 4, 4, 6, 6, null), (0..6).map(text::forward))
        val empty = SpokenText.of(" \n ", "a secret")
        assertTrue(empty.isEmpty)
        assertNull(empty.back(0))
        assertNull(empty.forward(0))
    }

    @Test
    fun `each paragraph is a piece, from any sentence on`() {
        assertEquals(listOf("Title.", "One. Two! Three?", "第一句。第二句。", "Last."), text.pieces(0, 100, joined = false).map { it.text })
        val rest = text.pieces(2, 100, joined = false)
        assertEquals("Two! Three?", rest.first().text)
        assertEquals(listOf(2, 2, 3), listOf(0, 4, 5).map { text.sentenceAt(rest.first(), it) })
    }

    @Test
    fun `short paragraphs share a piece for the own voice, which knows where it ends`() {
        val pieces = text.pieces(0, 24, joined = true)
        assertEquals(listOf("Title. One. Two! Three?", "第一句。第二句。 Last."), pieces.map { it.text })
        assertEquals(listOf(0 to 3, 4 to 6), pieces.map { it.first to it.last })
        assertEquals(4, text.forward(pieces.first().last))
    }

    @Test
    fun `a sentence too long for one piece is cut between words, and no piece is longer than asked`() {
        val long = SpokenText.of("Short. ${"word ".repeat(30)}end. After.\nNext.", "a secret")
        for (joined in listOf(true, false)) {
            val pieces = long.pieces(0, 40, joined)
            assertTrue(pieces.all { it.text.length <= 40 })
            assertEquals("Short. ${"word ".repeat(30)}end. After. Next.", pieces.joinToString(" ") { it.text })
        }
    }

    @Test
    fun `a password is gone before the text is cut`() {
        val said = SpokenText.of("The password is hunter2. Bye.", "a secret").pieces(0, 100, joined = false).joinToString { it.text }
        assertFalse("hunter2" in said, said)
        assertTrue("a secret" in said, said)
    }

    @Test
    fun `a selection is found in the paragraph nearest to where it was made`() {
        val twice = SpokenText.of("Run it. Then wait.\nDone.\nStop. Run it again.", "a secret")
        // Sentences: 0 Run it · 1 Then wait · 2 Done · 3 Stop · 4 Run it again
        assertEquals(1, twice.find("then *wait*", near = 0))
        assertEquals(0, twice.find("Run it", near = 0))
        assertEquals(4, twice.find("Run it", near = 2))
        // A selection over several sentences begins in its first.
        assertEquals(0, twice.find("it. Then wait.", near = 0))
        // Nothing like it is said: the paragraph's start, and never past the end.
        assertEquals(2, twice.find("x^2", near = 1))
        assertEquals(3, twice.find("", near = 9))
        assertEquals(0, SpokenText.of("", "a secret").find("x", near = 3))
    }
}
