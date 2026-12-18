package dev.locus

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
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
 *
 * The composition runs on a Recomposer of its own, not the window's. The window's runs on Compose's
 * per-thread AndroidUiDispatcher, which lives for the whole JVM. When an earlier test in the same JVM
 * leaves it a dispatch posted to the main looper, Robolectric's reset drops that message between tests.
 * The dispatcher still counts it as posted (scheduledTrampolineDispatch stays true) and never posts
 * again, so nothing composed through it recomposes for the rest of the run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [AskTileServiceTest.CollapsingTileShadow::class])
class VoiceTileLockTest {
    // Everything on the main looper (the lock's flows, the settings store, the composition), so idling
    // the looper finishes every step: no other thread, no real-time wait.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Frames on Robolectric's paused clock: the next frame is the next turn of the main looper. */
    private val frames = object : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R {
            yield()
            return onFrame(SystemClock.uptimeMillis() * NANOS_PER_MILLI)
        }
    }
    private val recomposer = Recomposer(scope.coroutineContext + frames)
    private var activity: ActivityController<ComponentActivity>? = null

    @After
    fun stop() {
        recomposer.cancel()
        activity?.pause()?.stop()?.destroy()
        scope.cancel()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /**
     * Hands state written outside the composition (the lock's flow, the back stack) to the Recomposer and
     * runs what the main looper has, for a few frames. Compose's GlobalSnapshotManager would send these
     * notifications, but it runs on the same AndroidUiDispatcher, so this test sends them itself.
     */
    private fun settle() {
        repeat(FRAMES) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MS))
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
        scope.launch(frames) { recomposer.runRecomposeAndApplyChanges() }
        // Started but not resumed, so the gate doesn't open Android's prompt by itself.
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create().start().visible().also { activity = it }
        val view = ComposeView(controller.get()).apply { setParentCompositionContext(recomposer) }
        controller.get().setContentView(view)
        view.setContent {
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
        settle()
        assertTrue(assertNotNull(lock.status.value).appLocked)

        intents.tryEmit(tileIntent())
        settle()
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack.toList(), "nothing opens behind the lock screen")

        lock.unlocked()
        settle()
        assertEquals(listOf(ConversationsRoute, ChatRoute("c1", voice = true)), backStack.toList())
    }

    private companion object {
        const val FRAMES = 10
        const val FRAME_MS = 16L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
