package dev.locus

import android.content.ComponentName
import android.content.Context
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.ThemeMode
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The start window's hold ([FirstScreen]) and the theme's copy for the first frame ([StartTheme]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class FirstScreenTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var shown = 0

    private fun activity(): ComponentActivity {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        return Robolectric.buildActivity(ComponentActivity::class.java).setup().get().also { it.setContentView(View(it)) }
    }

    /** Whether the window would draw its next frame. */
    private fun ComponentActivity.draws() = !findViewById<View>(android.R.id.content).viewTreeObserver.dispatchOnPreDraw()

    @Test
    fun `the start window stays until every screen that isn't there yet is`() {
        val activity = activity()
        val first = FirstScreen(activity) { shown++ }
        first.holdStartWindow()
        // The app's frame is there at once, Home a moment later.
        first.fullyDrawnReporter.addReporter()
        first.fullyDrawnReporter.addReporter()
        first.fullyDrawnReporter.removeReporter()
        assertFalse(activity.draws())
        assertEquals(0, shown)

        first.fullyDrawnReporter.removeReporter()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        assertTrue(activity.draws())
        assertTrue(activity.draws())
        assertEquals(1, shown)
        // The activity's own report counts to the frame that shows it.
        activity.window.decorView.viewTreeObserver.dispatchOnDraw()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.fullyDrawnReporter.isFullyDrawnReported)
    }

    @Test
    fun `the start window never stays longer than its limit`() {
        val activity = activity()
        FirstScreen(activity) { shown++ }.holdStartWindow()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FirstScreen.LIMIT_MS - 100))
        assertFalse(activity.draws())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertTrue(activity.draws())
        assertEquals(1, shown)
    }

    @Test
    fun `the next start has the theme before the settings are read, and only the theme`() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val g = TestGraph(backgroundScope, dispatcher = io)
        val theme = StartTheme(context, g.settingsRepository, backgroundScope, io)
        assertNull(theme.copy())
        g.settingsRepository.setAppearance { it.copy(theme = ThemeMode.DARK, pureBlack = true, startInLastChat = true) }
        theme.start()
        g.settingsRepository.appearance.first { it?.theme == ThemeMode.DARK }
        runCurrent()

        val next = StartTheme(context, g.settingsRepository, backgroundScope, io)
        assertEquals(AppearanceSettings(theme = ThemeMode.DARK, pureBlack = true), next.copy())
        assertEquals(setOf("theme", "pure_black", "dynamic_color"), context.getSharedPreferences("start_theme", Context.MODE_PRIVATE).all.keys)
    }

    @Test
    fun `a copy that makes no sense counts as none`() = runTest {
        val g = TestGraph(backgroundScope)
        context.getSharedPreferences("start_theme", Context.MODE_PRIVATE).edit().putString("theme", "PURPLE").putInt("pure_black", 1).commit()
        assertNull(StartTheme(context, g.settingsRepository, backgroundScope, StandardTestDispatcher(testScheduler)).copy())
    }
}
