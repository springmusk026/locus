package dev.locus

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.navigation3.runtime.NavKey
import dev.locus.core.data.lock.AppLock
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.TestGraph
import dev.locus.core.ui.AppLockGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The voice tile with Lock Locus on and Locus locked (docs/design/app-lock.md): the tile's intent goes
 * to MainActivity like every other way in, whose content sits behind `AppLockGate` and takes intents
 * from a replayed flow. Here the same arrangement (the real gate and lock, the tile's real intent, the
 * real back-stack move) shows the lock screen first and opens voice mode only after the unlock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [AskTileServiceTest.CollapsingTileShadow::class])
class VoiceTileLockTest {
    // Everything on the main looper (the lock's flows and the settings store, as Compose already is),
    // so idling the looper finishes every step: no other thread, no real-time wait.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun stop() = scope.cancel()

    /** Runs what the main looper has, across enough frames (on Robolectric's paused clock) for Compose to recompose. */
    private fun settle(until: () -> Boolean = { false }) {
        var frames = 0
        while (frames < FRAMES || (!until() && frames < MAX_FRAMES)) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MS))
            frames++
        }
    }

    /** What the tile hands Android when tapped. */
    private fun tileIntent(): Intent {
        val tile = Robolectric.buildService(VoiceTileService::class.java).create().get()
        tile.onClick()
        val shadow: AskTileServiceTest.CollapsingTileShadow = Shadow.extract(tile)
        return shadowOf(assertNotNull(shadow.collapsedTo)).savedIntent
    }

    @Test
    fun `with Locus locked the lock screen comes first, and voice mode opens after the unlock`() {
        val graph = TestGraph(scope, settings = AppSettings(appLock = AppLockSettings(enabled = true)), dispatcher = Dispatchers.Main.immediate)
        val lock = AppLock.forTest(graph.settingsRepository, device = { true }, scope = scope)
        // As MainActivity: intents wait in a replayed flow that the gated content collects.
        val intents = MutableSharedFlow<Intent>(replay = 1, extraBufferCapacity = 1)
        val backStack = mutableStateListOf<NavKey>(ConversationsRoute)
        // Started but not resumed, so the gate doesn't open Android's prompt by itself.
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().start().visible().get()
        activity.setContent {
            LocusTheme {
                AppLockGate(lock) {
                    LaunchedEffect(Unit) {
                        intents.collect { intent ->
                            val action = LaunchActions.resolve(intent.action) ?: return@collect
                            AppNavigation.launch(backStack, action, newChat = { open -> open("c1") }, focusAsk = {})
                        }
                    }
                }
            }
        }
        settle { lock.status.value != null }
        assertTrue(assertNotNull(lock.status.value).appLocked)

        intents.tryEmit(tileIntent())
        settle()
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack.toList(), "nothing opens behind the lock screen")

        lock.unlocked()
        settle { backStack.size > 1 }
        assertEquals(listOf(ConversationsRoute, ChatRoute("c1", voice = true)), backStack.toList())
    }

    private companion object {
        const val FRAMES = 10
        const val FRAME_MS = 16L

        /** Bound for waiting on an event: frames on the paused clock, not real time. */
        const val MAX_FRAMES = 600
    }
}
