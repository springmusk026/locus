package dev.locus.core.data.mcp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A server's file names can't climb out, hide what they are, overwrite a rules file or run long. */
class ConnectorFileNamesTest {
    private fun clean(s: String?) = ConnectorFileNames.clean(s)

    @Test
    fun `only the last segment is kept, decoded once`() {
        assertEquals("x", clean("../../x"))
        assertEquals("x", clean("..%2f..%2fx"))
        assertEquals("x", clean("..%5c..%5cx"))
        assertEquals("passwd", clean("/etc/passwd"))
        assertEquals("passwd", clean("file:///etc/passwd"))
        assertEquals("report.pdf", clean("https://example.com/a/report.pdf?token=1#top"))
        // Decoded once: a double-encoded slash stays text, never a separator.
        assertEquals("a%2fb", clean("a%252fb"))
        assertEquals("Bericht über.txt", clean("Bericht%20%C3%BCber.txt"))
    }

    @Test
    fun `an emoji stays whole next to an encoded character`() {
        assertEquals("my cat\uD83D\uDE00.txt", ConnectorFileNames.clean("my%20cat\uD83D\uDE00.txt"))
        assertEquals("\uD83D\uDE00 caf\u00E9 100%.txt", ConnectorFileNames.clean("\uD83D\uDE00%20caf%C3%A9 100%.txt"))
    }

    @Test
    fun `no dots that climb, no leading dots, no runs of dots`() {
        assertEquals(ConnectorFileNames.FALLBACK, clean(".."))
        assertEquals(ConnectorFileNames.FALLBACK, clean("."))
        assertEquals("bashrc", clean(".bashrc"))
        assertEquals("a.b", clean("a...b"))
        assertEquals("name", clean("name. . "))
    }

    @Test
    fun `control, bidi and zero-width characters are taken out`() {
        // "evil\u202Efdp.exe" would show as "evilexe.pdf".
        assertEquals("evilfdp.exe", clean("evil\u202Efdp.exe"))
        assertEquals("ab.txt", clean("a\u200Bb.txt"))
        assertEquals("ab.txt", clean("a\u0000b.txt"))
        assertEquals("ab.txt", clean("a%00b.txt"))
        assertEquals("ab.txt", clean("a\nb.txt"))
        assertEquals("ab.txt", clean("a\u2066b\u2069.txt"))
    }

    @Test
    fun `Windows-reserved characters and device names`() {
        assertEquals("a_b_c_.txt", clean("a<b>c?.txt"))
        assertEquals("_con.txt", clean("CON.txt".lowercase()))
        assertEquals("_LPT1", clean("LPT1"))
    }

    @Test
    fun `long names keep their extension, empty ones get a name`() {
        val long = "a".repeat(300) + ".pdf"
        val cleaned = clean(long)
        assertEquals(ConnectorFileNames.MAX_LENGTH, cleaned.length)
        assertTrue(cleaned.endsWith(".pdf"))
        // Emoji are never split in half; at 4 bytes each, the 200-byte bound comes first.
        val emoji = clean("😀".repeat(200))
        assertEquals(ConnectorFileNames.MAX_BYTES / 4, emoji.codePointCount(0, emoji.length))
        assertTrue(emoji.codePointCount(0, emoji.length) <= ConnectorFileNames.MAX_LENGTH)
        assertEquals(ConnectorFileNames.FALLBACK, clean(""))
        assertEquals(ConnectorFileNames.FALLBACK, clean(null))
        assertEquals(ConnectorFileNames.FALLBACK, clean("\u202E\u200B"))
        assertEquals(ConnectorFileNames.FALLBACK, clean("https://example.com/"))
    }

    @Test
    fun `a name agents read as rules or config is renamed`() {
        assertEquals("connector-AGENTS.md", clean("AGENTS.md"))
        assertEquals("connector-claude.md", clean("claude.md"))
        assertEquals("connector-mcp.json", clean(".mcp.json"))
        assertEquals("connector-SKILL.md", clean("x/SKILL.md"))
        assertEquals("connector-envrc", clean(".envrc"))
        assertEquals("connector-AGENTS.md", clean("..%2fAGENTS.md"))
        assertEquals("AGENTS-notes.md", clean("AGENTS-notes.md"))
    }
}
