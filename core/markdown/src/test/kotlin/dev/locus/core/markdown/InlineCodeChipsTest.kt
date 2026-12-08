package dev.locus.core.markdown

import androidx.compose.ui.geometry.Rect
import org.junit.Test
import kotlin.test.assertEquals

/** Inline code's chip hugs the code's glyphs on the line's baseline, not the whole line's height. */
class InlineCodeChipsTest {
    @Test
    fun `the chip spans the font's ascent to its descent around the baseline, plus its padding`() {
        // A 24px-tall line with its baseline at 18: a 14px mono font rises 13 above it and falls 4 below.
        assertEquals(Rect(8f, 4f, 52f, 23f), chipRect(left = 10f, right = 50f, baseline = 18f, ascent = -13f, descent = 4f, padH = 2f, padV = 1f))
    }
}
