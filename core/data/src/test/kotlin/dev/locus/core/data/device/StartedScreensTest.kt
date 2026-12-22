package dev.locus.core.data.device

import android.app.ActivityManager.RunningAppProcessInfo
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

    @Test fun `only foreground and visible processes show a screen, not a foreground service`() {
        assertTrue(StartedScreens.visibleFromImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND))
        assertTrue(StartedScreens.visibleFromImportance(RunningAppProcessInfo.IMPORTANCE_VISIBLE))
        assertFalse(StartedScreens.visibleFromImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE))
        assertFalse(StartedScreens.visibleFromImportance(RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE))
        assertFalse(StartedScreens.visibleFromImportance(RunningAppProcessInfo.IMPORTANCE_SERVICE))
        assertFalse(StartedScreens.visibleFromImportance(RunningAppProcessInfo.IMPORTANCE_CACHED))
    }
}
