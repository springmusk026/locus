package dev.locus

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.core.os.BundleCompat
import androidx.lifecycle.SavedStateHandle
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.shortcuts.ChatShortcuts
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Launch actions, shares and notification taps waiting for setup survive MainActivity being recreated and the
 * process dying, and each is handled once (#678).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PendingIntentsTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun TestScope.share(): ShareViewModel {
        val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        val lock = AppLock.forTest(g.settingsRepository, device = { false }, scope = backgroundScope)
        val shortcuts = ChatShortcuts(context, g.conversations, backgroundScope, lock)
        return host.add(ShareViewModel(context, g.conversations, g.settingsRepository, g.workspaceRepository, shortcuts))
    }

    private fun withShare(block: suspend TestScope.(ShareViewModel) -> Unit) = runTest {
        try {
            block(share())
        } finally {
            host.clear()
        }
    }

    private fun stack(vararg keys: NavKey) = mutableStateListOf(*keys)

    /** What Android gives the activity after the process died: [state]'s saved intents, written to a parcel and read back. */
    private fun afterProcessDeath(state: SavedStateHandle): SavedStateHandle {
        val saved = Bundle().apply { putParcelableArrayList(PendingIntents.KEY, ArrayList(state.get<ArrayList<Intent>>(PendingIntents.KEY).orEmpty())) }
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(saved)
            parcel.setDataPosition(0)
            val read = parcel.readBundle(Intent::class.java.classLoader)!!
            return SavedStateHandle(mapOf(PendingIntents.KEY to BundleCompat.getParcelableArrayList(read, PendingIntents.KEY, Intent::class.java)))
        } finally {
            parcel.recycle()
        }
    }

    private fun finishSetup(backStack: MutableList<NavKey>) {
        ScreenMoves.finishSetup(backStack, chatId = null)
        Snapshot.sendApplyNotifications()
    }

    @Test
    fun `a launch action waiting for setup is handled after the process died, once setup ends`() = withShare { share ->
        val state = SavedStateHandle()
        PendingIntents(state).apply {
            offer(OpenChatLink.attach(context, Intent(LaunchActions.WORKSPACE), "a"))
            // The activity goes while setup runs: its collector is cancelled before setup ends.
            val before = stack(OnboardingRoute)
            val job = launch { handleEach { AppIntents.handle(it, before, context, share) {} } }
            runCurrent()
            job.cancel()
            assertEquals(listOf<NavKey>(OnboardingRoute), before.toList())
        }

        // Back after Android killed Locus: setup's screen is restored, and the action still waits.
        val backStack = stack(OnboardingRoute)
        val job = launch { PendingIntents(afterProcessDeath(state)).handleEach { AppIntents.handle(it, backStack, context, share) {} } }
        runCurrent()
        assertEquals(listOf<NavKey>(OnboardingRoute), backStack.toList())
        finishSetup(backStack)
        runCurrent()
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), WorkspaceRoute()), backStack.toList())
        job.cancel()
    }

    @Test
    fun `the voice tile's action waiting for setup opens a voice chat after the activity is recreated`() = withShare { share ->
        val state = SavedStateHandle()
        PendingIntents(state).offer(Intent(LaunchActions.VOICE))
        val first = launch { PendingIntents(state).handleEach { AppIntents.handle(it, stack(OnboardingRoute), context, share) {} } }
        runCurrent()
        // Rotated during setup.
        first.cancel()

        val backStack = stack(OnboardingRoute)
        val job = launch { PendingIntents(state).handleEach { AppIntents.handle(it, backStack, context, share) {} } }
        runCurrent()
        finishSetup(backStack)
        runCurrent()
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (backStack.lastOrNull() !is ChatRoute) delay(10) } }
        assertTrue((backStack.last() as ChatRoute).voice)
        job.cancel()
    }

    @Test
    fun `an intent that was handled isn't handled again after recreation`() = withShare { share ->
        val state = SavedStateHandle()
        val handled = mutableListOf<String?>()
        val backStack = stack(ConversationsRoute)
        val first = launch { PendingIntents(state).handleEach { handled += it.action; AppIntents.handle(it, backStack, context, share) {} } }
        PendingIntents(state).offer(OpenChatLink.attach(context, Intent(LaunchActions.WORKSPACE), "a"))
        runCurrent()
        assertEquals(listOf<String?>(LaunchActions.WORKSPACE), handled)
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), WorkspaceRoute()), backStack.toList())
        first.cancel()

        // Recreated, and again after the process died: nothing waits, so nothing more opens.
        val again = launch { PendingIntents(state).handleEach { handled += it.action } }
        val restored = launch { PendingIntents(afterProcessDeath(state)).handleEach { handled += it.action } }
        runCurrent()
        assertEquals(listOf<String?>(LaunchActions.WORKSPACE), handled)
        again.cancel()
        restored.cancel()
    }

    @Test
    fun `intents that arrive during setup are each handled once it ends, in order`() = withShare { share ->
        val state = SavedStateHandle()
        val pending = PendingIntents(state)
        val handled = mutableListOf<String?>()
        val backStack = stack(OnboardingRoute)
        val job = launch { pending.handleEach { handled += it.action; AppIntents.handle(it, backStack, context, share) {} } }
        pending.offer(Intent(LaunchActions.WORKSPACE))
        runCurrent()
        // A widget tap while the first waits.
        pending.offer(Intent(LaunchActions.INSIGHTS))
        runCurrent()
        assertEquals(listOf<String?>(LaunchActions.WORKSPACE), handled)
        finishSetup(backStack)
        runCurrent()
        assertEquals(listOf<String?>(LaunchActions.WORKSPACE, LaunchActions.INSIGHTS), handled)
        assertEquals(AnalyticsRoute, backStack.last())
        job.cancel()
    }
}
