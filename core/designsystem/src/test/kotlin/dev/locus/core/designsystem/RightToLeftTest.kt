package dev.locus.core.designsystem

import androidx.compose.ui.unit.LayoutDirection
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A right-to-left layout mirrors what points along the reading direction (docs/design/localization.md). */
class RightToLeftTest {

    @Test
    fun `icons that point along the reading direction mirror`() {
        listOf(LocusIcons.Back, LocusIcons.ChevronRight, LocusIcons.ChevronLeft, LocusIcons.Restore, LocusIcons.Skip, LocusIcons.OpenExternal, LocusIcons.Speaker).forEach {
            assertTrue(it.autoMirror, it.name)
        }
    }

    @Test
    fun `icons that don't, and the chevron that turns to point up or down, stay as drawn`() {
        listOf(LocusIcons.Disclosure, LocusIcons.Send, LocusIcons.Close, LocusIcons.Check, LocusIcons.Play, LocusIcons.Search).forEach {
            assertFalse(it.autoMirror, it.name)
        }
    }

    @Test
    fun `scroll edges fade at the start for more before and at the end for more after`() {
        assertEquals(FadeSides(left = true, right = false), fadeSides(canScrollBackward = true, canScrollForward = false, LayoutDirection.Ltr))
        assertEquals(FadeSides(left = false, right = true), fadeSides(canScrollBackward = true, canScrollForward = false, LayoutDirection.Rtl))
        assertEquals(FadeSides(left = true, right = false), fadeSides(canScrollBackward = false, canScrollForward = true, LayoutDirection.Rtl))
        assertEquals(FadeSides(left = true, right = true), fadeSides(canScrollBackward = true, canScrollForward = true, LayoutDirection.Rtl))
        assertEquals(FadeSides(left = false, right = false), fadeSides(canScrollBackward = false, canScrollForward = false, LayoutDirection.Ltr))
    }
}
