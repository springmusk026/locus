package dev.locus.feature.chat

import org.junit.Test
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReplyShareTest {
    private val skipped: (String) -> String = { alt -> if (alt.isEmpty()) "Skipped" else "Skipped: $alt" }

    @Test
    fun markdownRedactsTokenShapes() {
        val fake = "sk-proj-" + "A1b2C3d4".repeat(5)
        val out = ReplyShare.markdown("  Use key $fake now.\n\n")
        assertEquals("Use key [redacted] now.", out)
    }

    @Test
    fun markdownKeepsAlreadyScrubbedText() {
        assertEquals("token is [secret] here", ReplyShare.markdown("token is [secret] here"))
    }

    @Test
    fun imagesBecomeItalicPlaceholders() {
        val text = "a ![Chart](https://example.com/c.png) b ![](data:image/png;base64,AAAA) c ![x](file:///tmp/x.png \"Title\")"
        assertEquals("a *Skipped: Chart* b *Skipped* c *Skipped: x*", ReplyShare.forImage(text, skipped))
    }

    @Test
    fun altIsTrimmed() {
        assertEquals("*Skipped: hi*", ReplyShare.forImage("![  hi ](https://example.com/a.png)", skipped))
    }

    @Test
    fun htmlImgTagsBecomePlaceholders() {
        val text = "<img src=\"https://example.com/a.png\" alt=\"Logo\"> and <IMG src='x.png'/>"
        assertEquals("*Skipped: Logo* and *Skipped*", ReplyShare.forImage(text, skipped))
    }

    @Test
    fun imagesInFencedCodeStay() {
        val backticks = "```md\n![a](https://example.com/a.png)\n```\n![b](https://example.com/b.png)"
        assertEquals("```md\n![a](https://example.com/a.png)\n```\n*Skipped: b*", ReplyShare.forImage(backticks, skipped))
        val tildes = "~~~\n<img src=\"x\">\n~~~\n<img src=\"y\" alt=\"z\">"
        assertEquals("~~~\n<img src=\"x\">\n~~~\n*Skipped: z*", ReplyShare.forImage(tildes, skipped))
    }

    @Test
    fun shorterFenceDoesNotCloseALongerOne() {
        val text = "````\n```\n![a](u)\n````\n![b](u)"
        assertEquals("````\n```\n![a](u)\n````\n*Skipped: b*", ReplyShare.forImage(text, skipped))
    }

    @Test
    fun imageInInlineCodeStays() {
        assertEquals("write `![a](u)` like so", ReplyShare.forImage("write `![a](u)` like so", skipped))
    }

    @Test
    fun forImageRedactsToo() {
        val fake = "sk-proj-" + "A1b2C3d4".repeat(5)
        assertFalse(ReplyShare.forImage("key $fake", skipped).contains("sk-proj"))
    }

    @Test
    fun lengthAndHeightLimits() {
        assertFalse(ReplyShare.tooLongForImage("a".repeat(12_000)))
        assertTrue(ReplyShare.tooLongForImage("a".repeat(12_001)))
        assertFalse(ReplyShare.fitsImage(1_080, 0))
        assertFalse(ReplyShare.fitsImage(0, 100))
        assertTrue(ReplyShare.fitsImage(1_080, 1))
        assertTrue(ReplyShare.fitsImage(1_080, 8_192))
        assertFalse(ReplyShare.fitsImage(1_080, 8_193))
        // A wide tablet sheet: under the height cap but over the pixel cap.
        assertTrue(ReplyShare.fitsImage(1_950, 8_192))
        assertFalse(ReplyShare.fitsImage(2_000, 8_192))
    }

    @Test
    fun fileNameUsesZoneAndAsciiDigits() {
        // 2025-03-01 14:25:30 UTC is 15:25:30 in Paris.
        val now = 1_740_839_130_000L
        assertEquals("Locus reply 2025-03-01 142530.png", ReplyShare.fileName(now, ZoneId.of("UTC")))
        assertEquals("Locus reply 2025-03-01 152530.png", ReplyShare.fileName(now, ZoneId.of("Europe/Paris")))
    }

    @Test
    fun `a reply shared as Markdown says first that an AI wrote it`() {
        assertEquals("_Written by AI_\n\nHello.\n\n```\nopen", ReplyShare.shared(" Hello.\n\n```\nopen", "Written by AI"))
    }
}
