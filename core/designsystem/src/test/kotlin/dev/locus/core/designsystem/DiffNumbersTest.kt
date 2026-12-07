package dev.locus.core.designsystem

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Line numbers and syntax colours in the diff sheet (docs/design/change-tracking.md, "Diff and history"). */
class DiffNumbersTest {
    private val diff = listOf(
        "--- a/water.py",
        "+++ b/water.py",
        "@@ -12,4 +12,5 @@ def schedule(beds):",
        " def water(bed):",
        "-    return 1",
        "+    # more for raised beds",
        "+    return litres(bed)",
        "     return 0",
        "@@ -98,2 +99,2 @@",
        "-x = 1",
        "+x = 2",
        "\\ No newline at end of file",
    )

    @Test
    fun `each line gets its old and new number from the hunk headers`() {
        val n = diffLineNumbers(diff)
        assertEquals(
            listOf(
                null, null, null,
                DiffLineNumbers(12, 12),
                DiffLineNumbers(13, null),
                DiffLineNumbers(null, 13),
                DiffLineNumbers(null, 14),
                DiffLineNumbers(14, 15),
                null,
                DiffLineNumbers(98, null),
                DiffLineNumbers(null, 99),
                null,
            ),
            n,
        )
        assertEquals(2, diffGutterDigits(n))
    }

    @Test
    fun `a removed line that looks like a file header is still numbered`() {
        val sql = listOf("@@ -1,2 +1,2 @@", "--- old comment", "+++ new comment", " SELECT 1;")
        assertEquals(listOf(null, DiffLineNumbers(1, null), DiffLineNumbers(null, 1), DiffLineNumbers(2, 2)), diffLineNumbers(sql))
    }

    @Test
    fun `lines outside a readable hunk have no numbers`() {
        val n = diffLineNumbers(listOf("+loose", "@@ weird @@", " a"))
        assertTrue(n.all { it == null })
        assertEquals(0, diffGutterDigits(n))
    }

    /** Colours every `#` comment to its line's end, and records each text it was asked to colour. */
    private class FakeHighlighter {
        val asked = mutableListOf<String>()
        fun colour(code: String): AnnotatedString {
            asked += code
            return buildAnnotatedString {
                append(code)
                var at = code.indexOf('#')
                while (at >= 0) {
                    val end = code.indexOf('\n', at).let { if (it < 0) code.length else it }
                    addStyle(SpanStyle(color = Color.Green), at, end)
                    at = code.indexOf('#', end)
                }
            }
        }
    }

    @Test
    fun `each side is coloured as one text and split back into its lines`() {
        val kinds = diffLineKinds(diff)
        val fake = FakeHighlighter()
        val code = highlightDiff(diff, kinds, fake::colour)
        // The new side (context and added lines) and the old side (context and removed lines), in order.
        assertEquals(
            listOf(
                "def water(bed):\n    # more for raised beds\n    return litres(bed)\n    return 0\nx = 2",
                "def water(bed):\n    return 1\n    return 0\nx = 1",
            ),
            fake.asked,
        )
        assertNull(code[0])
        assertNull(code[2])
        assertNull(code[11])
        assertEquals("    return 1", code[4]?.text)
        assertEquals("    # more for raised beds", code[5]?.text)
        assertEquals(listOf(4 to 26), code[5]!!.spanStyles.map { it.start to it.end })
        assertTrue(code[6]!!.spanStyles.isEmpty())
        assertEquals("    return 0", code[7]?.text)
        assertEquals("x = 1", code[9]?.text)
        assertEquals("x = 2", code[10]?.text)
    }

    @Test
    fun `a language the highlighter doesn't know leaves every line plain`() {
        assertTrue(highlightDiff(diff, diffLineKinds(diff)) { null }.all { it == null })
    }
}
