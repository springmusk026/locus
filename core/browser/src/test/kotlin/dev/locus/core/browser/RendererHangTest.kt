package dev.locus.core.browser

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RendererHangTest {
    private var now = 0L
    private val hang = RendererHang(limitMs = 15_000L) { now }

    @Test
    fun aHangIsStoppedOnlyOnceItHasLastedTheLimit() {
        assertFalse(hang.unresponsive(paused = false))
        now = 5_000L
        assertFalse(hang.unresponsive(paused = false))
        now = 15_000L
        assertTrue(hang.unresponsive(paused = false))
    }

    @Test
    fun answeringAgainStartsTheNextHangFromZero() {
        hang.unresponsive(paused = false)
        now = 10_000L
        hang.responsive()
        now = 20_000L
        assertFalse(hang.unresponsive(paused = false))
        now = 34_000L
        assertFalse(hang.unresponsive(paused = false))
        now = 35_000L
        assertTrue(hang.unresponsive(paused = false))
    }

    @Test
    fun anOpenDialogIsNeverAHang() {
        hang.unresponsive(paused = false)
        now = 30_000L
        // The page waits on confirm(): that's the user's or agent's turn, not a stuck page.
        assertFalse(hang.unresponsive(paused = true))
        // The dialog is answered and the page is stuck after all: the count starts again.
        now = 31_000L
        assertFalse(hang.unresponsive(paused = false))
        now = 46_000L
        assertTrue(hang.unresponsive(paused = false))
    }

    @Test
    fun aTimedOutCallStopsTheRendererOnlyWhenNothingElseExplainsIt() {
        assertTrue(RendererHang.stopAfterTimeout(probeAnswered = false, dialogOpen = false, ownRenderer = true))
        // The page answered a trivial probe: it was only busy, or the call was lost in a navigation.
        assertFalse(RendererHang.stopAfterTimeout(probeAnswered = true, dialogOpen = false, ownRenderer = true))
        assertFalse(RendererHang.stopAfterTimeout(probeAnswered = false, dialogOpen = true, ownRenderer = true))
        // Without its own profile the agent shares the app's renderer; stopping it would take other WebViews down.
        assertFalse(RendererHang.stopAfterTimeout(probeAnswered = false, dialogOpen = false, ownRenderer = false))
    }
}
