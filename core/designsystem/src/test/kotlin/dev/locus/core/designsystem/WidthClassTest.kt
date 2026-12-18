package dev.locus.core.designsystem

import androidx.compose.ui.unit.dp
import org.junit.Test
import kotlin.test.assertEquals

/** Window width classes and the centred column (docs/design/adaptive-layout.md). */
class WidthClassTest {

    @Test
    fun `width classes change at Material's 600 and 840dp breakpoints`() {
        assertEquals(WidthClass.Compact, widthClassOf(0.dp))
        assertEquals(WidthClass.Compact, widthClassOf(599.dp))
        assertEquals(WidthClass.Compact, widthClassOf(599.9.dp))
        assertEquals(WidthClass.Medium, widthClassOf(600.dp))
        assertEquals(WidthClass.Medium, widthClassOf(839.dp))
        assertEquals(WidthClass.Expanded, widthClassOf(840.dp))
        assertEquals(WidthClass.Expanded, widthClassOf(1280.dp))
    }

    @Test
    fun `two panes need expanded width and a tablet's height, so a landscape phone stays one pane`() {
        assertEquals(false, twoPaneOf(915.dp, 411.dp))
        assertEquals(true, twoPaneOf(1280.dp, 800.dp))
        assertEquals(true, twoPaneOf(840.dp, 480.dp))
        assertEquals(false, twoPaneOf(840.dp, 479.dp))
        // Tall but not wide: a tablet in portrait, a foldable.
        assertEquals(false, twoPaneOf(800.dp, 1280.dp))
        assertEquals(false, twoPaneOf(700.dp, 900.dp))
    }

    @Test
    fun `a column centres only once the room is wider than its cap`() {
        assertEquals(0.dp, centringInset(360.dp))
        assertEquals(0.dp, centringInset(840.dp))
        assertEquals(220.dp, centringInset(1280.dp))
        assertEquals(50.dp, centringInset(500.dp, max = 400.dp))
    }

    @Test
    fun `the list pane leaves the chat beside it room at expanded width`() {
        // At the narrowest expanded window the chat still gets more than a phone's width.
        assert(Sizes.contentMax - Sizes.listPane >= Sizes.listPane)
    }
}
