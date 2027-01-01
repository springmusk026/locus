package dev.locus.core.data.agent

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The notification about screen-off time (docs/design/stay-awake.md): one, not one per run, and none for who knows. */
class WakeNoticesTest {
    private val notices = WakeNotices()

    @Test
    fun `it is said once, and not again by the next run`() {
        assertEquals(true, notices.tell(WakeStop.LIMIT))
        assertNull(notices.tell(WakeStop.LIMIT))
    }

    @Test
    fun `one taken down before the user saw to it comes back without a sound`() {
        notices.tell(WakeStop.LIMIT)
        notices.withdrawn()
        assertEquals(false, notices.tell(WakeStop.LIMIT))
        assertNull(notices.tell(WakeStop.LIMIT))
    }

    @Test
    fun `swiped away after something new was said, it stays away`() {
        notices.tell(WakeStop.LIMIT)
        notices.withdrawn()
        // The phone got hot before the first one came back: that is news, and the user swipes it away.
        assertEquals(true, notices.tell(WakeStop.PHONE))
        assertNull(notices.tell(WakeStop.PHONE))
    }

    @Test
    fun `the offer nobody saw to is back after another reason took its place`() {
        notices.tell(WakeStop.LIMIT)
        notices.withdrawn()
        // Battery saver for a while, then the charger: the run goes on and both are taken down.
        notices.tell(WakeStop.PHONE)
        notices.withdrawn()
        assertEquals(false, notices.tell(WakeStop.LIMIT))
        assertNull(notices.tell(WakeStop.LIMIT))
        assertEquals(false, notices.tell(WakeStop.PHONE))
    }

    @Test
    fun `who closed it in a chat isn't told that by a notification, until there is time again`() {
        notices.close("a", WakeStop.LIMIT)
        assertNull(notices.tell(WakeStop.LIMIT))
        notices.offerAgain(usual = true)
        assertFalse(notices.isClosed("a", WakeStop.LIMIT))
        assertEquals(true, notices.tell(WakeStop.LIMIT))
    }

    @Test
    fun `closing one reason doesn't hide another`() {
        notices.close("a", WakeStop.LIMIT)
        assertFalse(notices.isClosed("a", WakeStop.LONG_LIMIT))
        assertEquals(true, notices.tell(WakeStop.LONG_LIMIT))
    }

    @Test
    fun `time for the longer limit only brings back only its own end`() {
        notices.close("a", WakeStop.LONG_LIMIT)
        notices.close("a", WakeStop.PHONE)
        notices.offerAgain(usual = false)
        assertFalse(notices.isClosed("a", WakeStop.LONG_LIMIT))
        assertTrue(notices.isClosed("a", WakeStop.PHONE), "a phone that is hot on and off says it once")
    }

    @Test
    fun `a deleted chat's closing goes with it`() {
        notices.close("a", WakeStop.LIMIT)
        notices.forget("a")
        assertEquals(true, notices.tell(WakeStop.LIMIT))
    }

    @Test
    fun `a coding agent's chat shows the reason until its user closes it`() = runTest {
        val working = flowOf(setOf("a", "b"))
        assertNull(notices.shownIn("a", working).first())
        notices.stop.value = WakeStop.LIMIT
        assertEquals(WakeStop.LIMIT, notices.shownIn("a", working).first())
        assertNull(notices.shownIn("c", working).first(), "its agent only waits for the user: another chat's run is meant")
        notices.close("a", WakeStop.LIMIT)
        assertNull(notices.shownIn("a", working).first())
        assertEquals(WakeStop.LIMIT, notices.shownIn("b", working).first())
    }

    @Test
    fun `the longer limit is news of its own`() {
        notices.tell(WakeStop.LIMIT)
        notices.keepGoing()
        assertEquals(true, notices.tell(WakeStop.LONG_LIMIT))
    }

    @Test
    fun `Keep going is for what runs now, and the next run asks again`() {
        notices.tell(WakeStop.LIMIT)
        notices.keepGoing()
        assertTrue(notices.keepGoing.value)
        notices.endKeepGoing()
        assertFalse(notices.keepGoing.value)
        assertEquals(true, notices.tell(WakeStop.LIMIT))
        // Without it, a run's end changes nothing.
        notices.endKeepGoing()
        assertNull(notices.tell(WakeStop.LIMIT))
    }
}
