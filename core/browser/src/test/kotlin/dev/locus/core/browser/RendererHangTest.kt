package dev.locus.core.browser

import org.junit.Test
import kotlin.test.assertEquals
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

    @Test
    fun whenLocusStopsAHungPageOnlyThatTabClosesAndTheOthersReload() {
        // All agent tabs, in every chat, share the stopped renderer: each one hears it went away.
        val tabs = listOf("chat A tab 1", "chat A tab 2 (hung)", "chat B tab 1")
        val fates = tabs.associateWith { RendererHang.afterGone(stoppedByLocus = true, hungTab = it.endsWith("(hung)"), reloadedLately = false) }
        assertEquals(
            mapOf(
                "chat A tab 1" to RendererHang.Gone.RELOAD,
                "chat A tab 2 (hung)" to RendererHang.Gone.CLOSE,
                "chat B tab 1" to RendererHang.Gone.RELOAD,
            ),
            fates,
        )
    }

    @Test
    fun aRealCrashStillClosesEveryTab() {
        assertEquals(RendererHang.Gone.CRASHED, RendererHang.afterGone(stoppedByLocus = false, hungTab = false, reloadedLately = false))
        assertEquals(RendererHang.Gone.CRASHED, RendererHang.afterGone(stoppedByLocus = false, hungTab = true, reloadedLately = true))
    }

    @Test
    fun aTabReloadedByTheLastStopIsClosedWhenTheRendererIsStoppedAgain() {
        // Locus may have taken the wrong tab for the hung one; the real one hangs again after its reload.
        assertEquals(RendererHang.Gone.CLOSE, RendererHang.afterGone(stoppedByLocus = true, hungTab = false, reloadedLately = true))
    }

    @Test
    fun `a tab re-created for this stop that hears the same renderer's death late reloads again, then closes`() {
        // Its fresh WebView was made while Chromium was still telling the tabs the renderer died.
        assertEquals(RendererHang.Gone.RELOAD, RendererHang.afterGone(stoppedByLocus = true, hungTab = false, reloadedLately = false, reloadsThisStop = 1))
        // It keeps hearing it: not a loop to feed.
        assertEquals(RendererHang.Gone.CLOSE, RendererHang.afterGone(stoppedByLocus = true, hungTab = false, reloadedLately = false, reloadsThisStop = RendererHang.MAX_RELOADS_PER_STOP))
    }

    @Test
    fun `a navigation whose tab was reloaded under it reports the reload, not a loaded page`() = kotlinx.coroutines.test.runTest {
        val load = kotlinx.coroutines.CompletableDeferred<Unit>()
        PageLoads.reloaded(load)
        val e = kotlin.test.assertFailsWith<dev.locus.core.agent.ToolException> { PageLoads.check(load) }
        assertTrue("reloaded this tab" in e.message.orEmpty(), e.message)
        // Loaded, or still loading when the wait ran out: the navigation goes on as before.
        PageLoads.check(kotlinx.coroutines.CompletableDeferred(Unit))
        PageLoads.check(kotlinx.coroutines.CompletableDeferred())
    }
}
