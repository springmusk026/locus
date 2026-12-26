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

    @Test
    fun `long thinking before the answer doesn't use up what's read`() {
        assertEquals("All tests pass.", plain("<think>" + "Let me see. ".repeat(500) + "</think>\n\nAll tests pass."))
    }

    @Test
    fun `code between three backticks within a line is no code block`() {
        assertEquals("npm test passes now.\nNext step.", plain("```npm test``` passes now.\nNext step."))
    }

    @Test
    fun `type parameters and comparisons are text, HTML tags go`() {
        assertEquals("Changed Map<String, Int> to List<Foo>. If a <b and c> d.", plain("Changed Map<String, Int> to List<Foo>. If a <b and c> d."))
        assertEquals("Title and bold, a break", plain("<h2 align=\"center\">Title</h2> and <b>bold</b>, <br/>a break"))
    }

    @Test
    fun `long addresses don't end the text early or show half a link, and what's left out is marked`() {
        val links = (1..12).joinToString(" ") { "[w$it](https://example.com/${"x".repeat(300)})" }
        assertEquals((1..12).joinToString(" ") { "w$it" }, plain(links))
        val endless = plain((1..60).joinToString(" ") { "[w$it](https://example.com/${"x".repeat(300)})" })
        assertTrue(endless.startsWith("w1 w2") && endless.endsWith("…") && "](" !in endless && "[" !in endless, endless)
        assertTrue(plain((1..500).joinToString("\n\n") { "Line $it" }).endsWith("…"))
    }

    @Test
    fun `a reply of only a picture has no words`() {
        assertEquals("", plain("![](chart.png)"))
        assertEquals("", plain("![](data:image/png;base64,${"iVBOR".repeat(20_000)})"))
        // Without an end, as in a reply cut short.
        assertEquals("", plain("![](data:image/png;base64,${"iVBOR".repeat(20_000)}"))
    }

    @Test
    fun `a picture inside the reply is its description, and what follows it stays`() {
        val picture = "![The chart](data:image/png;base64,${"iVBOR".repeat(20_000)}"
        assertEquals("The chart shows May.", plain("$picture) shows May."))
        assertEquals("The chart…", plain(picture))
    }

    @Test
    fun `code that looks like a picture's address stays as written`() {
        assertEquals("Use Image(data:bytes) here.", plain("Use Image(data:bytes) here."))
        assertEquals("Use Image(data:bytes) or ![x](data:abc) here.", plain("Use `Image(data:bytes)` or `![x](data:abc)` here."))
        assertEquals("val a = \"![x](data:abc)\"\nThe end", plain("```\nval a = \"![x](data:abc)\"\n```\n![The end](DATA:image/png;base64,abc)"))
        assertEquals("a, b and ![c](data:z).", plain("![a](data:x), [b](data:y) and `![c](data:z)`."))
        // A long line of code is only cut.
        assertEquals("a[0](" + "x".repeat(14) + "…", plain("```\na[0](" + "x".repeat(5_000), max = 20))
    }

    @Test
    fun `backticks close at as many of them`() {
        assertEquals("a ` b and c", plain("``a ` b`` and `c`"))
        assertEquals("`` left open", plain("`` left open"))
    }

    @Test
    fun `text of exactly the limit says when more was left out`() {
        assertEquals("one two", plain("one two\n\n", max = 7))
        assertEquals("one tw…", plain("one two\n\nthree", max = 7))
    }

    @Test
    fun `tags go in capitals too, and types in capitals stay`() {
        assertEquals("one two", plain("one<BR/> <STRONG CLASS=\"x\">two</STRONG>"))
        assertEquals("Box<A>, List<Table>", plain("Box<A>, List<Table><details open><video controls=\"1\" src=a.mp4>"))
    }

    @Test
    fun `a very long line of marks neither overflows nor takes long`() {
        val many = 200_000
        val lines = listOf(
            "[".repeat(many), "`".repeat(many) + "a", "* ".repeat(many), "- ".repeat(many) + "x", "|-".repeat(many), "|-".repeat(many) + "x",
            "> ".repeat(many) + "x", "<a" + " b=c".repeat(many) + ">", "<a" + " b=c".repeat(many), "*a ".repeat(many), "![".repeat(many), "[a](".repeat(many),
            "` ".repeat(many), "`` ` ".repeat(many) + "x", (1..600).joinToString(" ") { "`".repeat(it) }, "](data:".repeat(many), "![](data:x)".repeat(many),
        )
        val took = kotlin.time.measureTime { lines.forEach { plain(it) } }
        assertTrue(took.inWholeSeconds < 20, "$took")
        // The rules shared with read aloud get whole lines.
        assertTrue(PlainMarkdown.TABLE_RULE.matches("|-".repeat(many) + "|") && PlainMarkdown.RULE.matches("- ".repeat(many).trim()))
        val marks = kotlin.time.measureTime { PlainMarkdown.marks("` ``".repeat(5_000)) }
        assertTrue(marks.inWholeSeconds < 5, "$marks")
        assertEquals("x", PlainMarkdown.linePrefix("> ".repeat(many) + "x"))
    }
}
