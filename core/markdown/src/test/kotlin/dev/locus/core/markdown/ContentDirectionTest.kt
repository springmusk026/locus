package dev.locus.core.markdown

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.LayoutDirection
import com.mikepenz.markdown.annotator.DefaultAnnotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.Test
import kotlin.test.assertEquals

/** Which way a Markdown block reads, and code inside right-to-left text (#974). */
class ContentDirectionTest {

    @Test
    fun `a block reads by its first letter outside code and addresses`() {
        assertEquals(LayoutDirection.Rtl, blockDirection("1. شغّل `npm test`\n2. Restart"))
        assertEquals(LayoutDirection.Rtl, blockDirection("- `npm test` يشغّل الاختبارات"))
        assertEquals(LayoutDirection.Rtl, blockDirection("- https://example.com فيه الشرح"))
        assertEquals(LayoutDirection.Ltr, blockDirection("- Say مرحبا"))
        assertEquals(LayoutDirection.Ltr, blockDirection("- `ls`"))
        assertEquals(null, blockDirection("1. 2 + 2"))
    }

    /** What the renderer builds for [markdown]'s first paragraph, with the invisible marks written as `<` and `>`. */
    private fun marks(markdown: String): String {
        val root = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(markdown)
        val paragraph = root.children.first { it.type == MarkdownElementTypes.PARAGRAPH }
        val settings = DefaultAnnotatorSettings(
            linkTextSpanStyle = TextLinkStyles(), codeSpanStyle = SpanStyle(), annotator = isolatingCode(), highlightSpanStyle = SpanStyle(),
            referenceLinkHandler = null, linkInteractionListener = null,
        )
        return buildAnnotatedString { buildMarkdownAnnotatedString(markdown, paragraph, settings) }.text.replace('\u2066', '<').replace('\u2069', '>')
    }

    @Test
    fun `code in an Arabic sentence is kept apart, and in English left alone`() {
        assertEquals("شغّل < ./gradlew test --info > ثم انتظر", marks("شغّل `./gradlew test --info` ثم انتظر").replace(Regex("<\\s*"), "< ").replace(Regex("\\s*>"), " >"))
        assertEquals(false, marks("Run `ls /etc/` now").any { it == '<' || it == '>' })
    }

    /** An isolate left open would turn the rest of the paragraph around. */
    @Test
    fun `every mark is closed before the text after it, also at the end of bold text`() {
        for (text in listOf("افتح **الملف `a/b.kt`** الآن", "افتح `a` و`b`، ثم *`c`* هنا", "**`a`** ثم")) {
            var depth = 0
            val out = marks(text)
            out.forEach { c ->
                if (c == '<') depth++
                if (c == '>') depth = (depth - 1).coerceAtLeast(0)
                if (Character.getDirectionality(c) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) assertEquals(0, depth, out)
            }
        }
    }
}
