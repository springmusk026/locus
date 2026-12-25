package dev.locus.core.model

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A reply's Markdown as a notification shows it (#975). */
class PlainMarkdownTest {
    private fun plain(markdown: String, max: Int = 600) = PlainMarkdown.of(markdown, max)

    @Test
    fun `marks go and words stay`() {
        assertEquals("Result\nThis is bold, italic, gone and x.", plain("## Result\n\nThis is **bold**, *italic*, ~~gone~~ and `x`."))
        assertEquals("• first\n• done\n1. one\nquoted", plain("- first\n- [x] done\n1) one\n> quoted\n\n---"))
        assertEquals("See the docs or https://example.org/x_y_z and https://x.y.", plain("See [the docs](https://example.com/a) or https://example.org/x_y_z and <https://x.y>."))
    }

    @Test
    fun `code is kept exactly as written, inside marks too`() {
        assertEquals("Changed __init__.py and List<String> in a*b*c", plain("Changed **`__init__.py`** and `List<String>` in `a*b*c`"))
        assertEquals("Run this:\nnpm install **\n# not a heading\nDone.", plain("Run this:\n\n```sh\nnpm install **\n# not a heading\n```\n\nDone."))
        assertEquals("val a = 1", plain("```\nval a = 1"))
        assertEquals("Use read_file here, 2 * 3 * 4.", plain("<think>a plan</think>Use read_file here, 2 * 3 * 4."))
    }

    @Test
    fun `a table is its cells`() {
        assertEquals("Plan · Cost\nPro · 20", plain("| **Plan** | Cost |\n|---|:-:|\n| Pro | 20 |"))
    }

    @Test
    fun `long text is cut at a word, and an emoji never in half`() {
        assertEquals("one two…", plain("one two three", max = 11))
        val emoji = plain("\uD83D\uDE00".repeat(20), max = 10)
        assertTrue(emoji.length <= 10 && emoji.dropLast(1).length % 2 == 0, emoji)
        assertEquals("", plain("***\n\n"))
    }
}
