package dev.locus.core.data.device

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.time.Duration
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Whether a Locus screen is visible ([dev.locus.core.model.DeviceState.uiHidden]) as the real [AndroidDeviceConditions]
 * reads it from real activities going through their lifecycle (#658, #810): opened from the launcher, two activities,
 * a rotation, built with a screen already open, and built off the main thread.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class ScreenVisibilityTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    /**
     * Moves as `ProcessLifecycleOwner` does: STARTED from the first activity start, CREATED 700 ms after the last stop,
     * not during a rotation. Robolectric doesn't run androidx.startup, so the real one is never attached here.
     */
    private class ProcessLifecycle(app: Application) : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.CREATED }
        override val lifecycle: Lifecycle get() = registry
        private var started = 0
        private val handler = Handler(Looper.getMainLooper())
        private val stop = Runnable { if (started == 0) registry.currentState = Lifecycle.State.CREATED }

        init {
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    started++
                    handler.removeCallbacks(stop)
                    if (!registry.currentState.isAtLeast(Lifecycle.State.STARTED)) registry.currentState = Lifecycle.State.STARTED
                }

                override fun onActivityStopped(activity: Activity) {
                    started--
                    if (started == 0) handler.postDelayed(stop, 700)
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            })
        }
    }

    private fun AndroidDeviceConditions.hidden() = state.value.uiHidden

    private fun open(): ActivityController<Activity> = Robolectric.buildActivity(Activity::class.java).setup()

    private fun ActivityController<Activity>.leave() = pause().stop()

    /** Runs what's due on the main thread within [ms], as Android would while nothing else happens. */
    private fun idle(ms: Long = 1_000) = Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test fun `opened from the launcher, leaving Locus hides it`() {
        // In Application.onCreate the process already has foreground importance, and no activity has started.
        val importance = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance
        assertEquals(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND, importance)
        val conditions = AndroidDeviceConditions(app)
        assertTrue(conditions.hidden(), "hidden until the first activity starts: nothing is loaded yet")

        val main = open()
        assertFalse(conditions.hidden())
        main.leave()
        assertTrue(conditions.hidden(), "the activity it saw start has stopped")
        idle()
        assertTrue(conditions.hidden())
    }

    @Test fun `with a second activity over the first, hidden only once both have stopped`() {
        val process = ProcessLifecycle(app)
        val conditions = AndroidDeviceConditions(app, process.lifecycle)
        val first = open()
        val second = open()
        first.leave()
        assertFalse(conditions.hidden(), "the second is still on screen")
        idle()
        assertFalse(conditions.hidden())
        second.leave()
        assertTrue(conditions.hidden())
        idle()
        assertTrue(conditions.hidden())
    }

    @Test fun `a rotation doesn't hide it, and leaving after one does`() {
        val process = ProcessLifecycle(app)
        val conditions = AndroidDeviceConditions(app, process.lifecycle)
        val main = open()
        main.recreate()
        assertFalse(conditions.hidden())
        idle()
        assertFalse(conditions.hidden(), "not hidden for good after the recreate")
        main.leave()
        assertTrue(conditions.hidden())
    }

    @Test fun `built with a screen already open, then a second opens over it`() {
        val process = ProcessLifecycle(app)
        val first = open()
        val conditions = AndroidDeviceConditions(app, process.lifecycle)
        assertFalse(conditions.hidden(), "it never saw the first start")
        val second = open()
        first.leave()
        assertFalse(conditions.hidden())
        second.leave()
        assertTrue(conditions.hidden())
        idle()
        val again = open()
        assertFalse(conditions.hidden())
        again.leave()
        assertTrue(conditions.hidden(), "the count is right afterwards too")
    }

    @Test fun `built off the main thread while an activity starts, the count is still right`() {
        val process = ProcessLifecycle(app)
        lateinit var conditions: AndroidDeviceConditions
        thread { conditions = AndroidDeviceConditions(app, process.lifecycle) }.join()
        // The seed and the callbacks are set up on the main thread, which hasn't run yet; the activity starts first.
        val main = open()
        idle()
        assertFalse(conditions.hidden())
        main.leave()
        assertTrue(conditions.hidden())
        idle()
        val again = open()
        assertFalse(conditions.hidden())
        again.leave()
        assertTrue(conditions.hidden())
    }

    @Test fun `built just after the last stop, while the process still says started, it hides once the process stops`() {
        val process = ProcessLifecycle(app)
        open().leave()
        // Within the process lifecycle's 700 ms: it still says an activity is started.
        val conditions = AndroidDeviceConditions(app, process.lifecycle)
        assertFalse(conditions.hidden())
        idle()
        assertTrue(conditions.hidden(), "corrected when the process lifecycle stops")
        val main = open()
        main.leave()
        assertTrue(conditions.hidden(), "no activity left counted from the seed")
    }
}
