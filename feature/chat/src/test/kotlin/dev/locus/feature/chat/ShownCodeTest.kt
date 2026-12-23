package dev.locus.feature.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import dev.snipme.highlights.model.SyntaxLanguage
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** What a code block shows while its colours are worked out ([shownCode]). */
class ShownCodeTest {
    private val coloured = buildAnnotatedString {
        withStyle(SpanStyle(color = Color.Red)) { append("val") }
        append(" a = 1\n")
    }
    private val grown = coloured.text + "val b = 2\n"

    @Test
    fun `a new line waits for its colours while the block is written`() {
        assertSame(coloured, shownCode(coloured, grown, streaming = true))
    }

    @Test
    fun `a finished block shows all its text at once`() {
        val shown = shownCode(coloured, grown, streaming = false)
        assertEquals(grown, shown.text)
        assertEquals(coloured.spanStyles, shown.spanStyles)
        assertEquals(grown, shownCode(AnnotatedString(""), grown, streaming = false).text)
    }

    @Test
    fun `a long block being written shows new text plain until appends pause`() {
        val long = coloured.text + "x".repeat(5_000)
        assertEquals(long, shownCode(coloured, long, streaming = true).text)
        assertEquals(long, shownCode(AnnotatedString(""), long, streaming = true).text)
    }

    @Test
    fun `text that changed rather than grew shows at once`() {
        assertEquals("fun main()", shownCode(coloured, "fun main()", streaming = true).text)
    }

    @Test
    fun `colours for the whole text are used as they are`() {
        assertSame(coloured, shownCode(coloured, coloured.text, streaming = true))
        assertSame(coloured, shownCode(coloured, coloured.text, streaming = false))
    }

    private fun streamed(dark: Boolean = true) = StreamedColours(HighlightKey(coloured.text, SyntaxLanguage.KOTLIN, dark), coloured)

    @Test
    fun `a finished block keeps the colours it had while it was written`() {
        val shown = colouredSoFar(streamed(), grown, SyntaxLanguage.KOTLIN, isDark = true)
        assertEquals(grown, shown.text)
        assertEquals(coloured.spanStyles, shown.spanStyles)
        // Without its last line break too.
        val trimmed = colouredSoFar(streamed(), coloured.text.trimEnd(), SyntaxLanguage.KOTLIN, isDark = true)
        assertEquals(coloured.text.trimEnd(), trimmed.text)
        assertEquals(coloured.spanStyles, trimmed.spanStyles)
    }

    @Test
    fun `colours of another block, language or theme are never used`() {
        val none = listOf(
            colouredSoFar(null, grown, SyntaxLanguage.KOTLIN, isDark = true),
            colouredSoFar(streamed(dark = false), grown, SyntaxLanguage.KOTLIN, isDark = true),
            colouredSoFar(streamed(), grown, SyntaxLanguage.JAVA, isDark = true),
            colouredSoFar(streamed(), "fun main()", SyntaxLanguage.KOTLIN, isDark = true),
        )
        assertEquals(listOf(grown, grown, grown, "fun main()"), none.map { it.text })
        assertEquals(emptyList(), none.flatMap { it.spanStyles })
    }
}
