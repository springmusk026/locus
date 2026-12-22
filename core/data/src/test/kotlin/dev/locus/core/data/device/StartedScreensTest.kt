package dev.locus.core.data.device

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Whether a Locus screen is visible, from activity starts and stops (#658). */
class StartedScreensTest {
    @Test fun `a process started for a scheduled run, with no screen, is hidden from the start`() {
        val screens = StartedScreens(visibleAtStart = false)
        assertTrue(screens.hidden)
        assertFalse(screens.started(), "the user opens the app")
        assertTrue(screens.stopped(changingConfigurations = false))
    }

    @Test fun `created after the activity started, its stop still ends at hidden`() {
        val screens = StartedScreens(visibleAtStart = true)
        assertFalse(screens.hidden)
        assertTrue(screens.stopped(changingConfigurations = false), "a stop with no start counted")
        // Never below zero: one start makes it visible again, one stop hidden.
        assertTrue(screens.stopped(changingConfigurations = false))
        assertFalse(screens.started())
        assertTrue(screens.stopped(changingConfigurations = false))
    }

    @Test fun `rotation doesn't flip it to hidden`() {
        val screens = StartedScreens(visibleAtStart = false)
        screens.started()
        assertFalse(screens.stopped(changingConfigurations = true))
        assertFalse(screens.started(), "the recreated activity")
        assertTrue(screens.stopped(changingConfigurations = false))
    }

    @Test fun `rotation of an activity started before it existed doesn't flip it either`() {
        val screens = StartedScreens(visibleAtStart = true)
        assertFalse(screens.stopped(changingConfigurations = true))
        assertFalse(screens.started())
        assertTrue(screens.stopped(changingConfigurations = false))
    }

    @Test fun `with two activities it's hidden only once both have stopped`() {
        val screens = StartedScreens(visibleAtStart = false)
        screens.started()
        screens.started() // a second activity (the share target) on top
        assertFalse(screens.stopped(changingConfigurations = false))
        assertTrue(screens.stopped(changingConfigurations = false))
    }

    @Test fun `an activity counted from the seed that had already stopped is cleared when the process stops`() {
        // Built within the process lifecycle's 700 ms after the last stop: it still said started.
        val screens = StartedScreens(visibleAtStart = true)
        assertTrue(screens.processStopped())
        assertFalse(screens.started())
        assertTrue(screens.stopped(changingConfigurations = false), "no phantom activity keeps it visible")
    }

    @Test fun `the process stopping doesn't hide a screen counted as started`() {
        val screens = StartedScreens(visibleAtStart = false)
        screens.started()
        assertFalse(screens.processStopped())
        assertTrue(screens.stopped(changingConfigurations = false))
    }
}
