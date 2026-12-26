package dev.locus

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame

/** A share or notification brings an open chat up from under an editor ([AppNavigation.openChat]), on the screens as they're shown. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ChatComesUpTest {
    class Kept : ViewModel() {
        var closed = false

        override fun onCleared() {
            closed = true
        }
    }

    @Test
    fun `the text in an editor above the chat is there after Back, and the chat keeps its screen`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        val backStack = mutableStateListOf<NavKey>(ConversationsRoute, ChatRoute("a"))
        lateinit var chat: Kept
        lateinit var editor: Kept
        lateinit var text: MutableState<String>
        CoroutineScope(dispatcher + frames).launch { recomposer.runRecomposeAndApplyChanges() }
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activity.get().setContent(recomposer) {
            NavDisplay(
                backStack,
                onBack = {},
                entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
                entryProvider = entryProvider {
                    entry<ConversationsRoute> { On("home") }
                    entry<ChatRoute> {
                        On("chat")
                        chat = viewModel()
                    }
                    entry<WorkspaceRoute> {
                        On("editor")
                        editor = viewModel()
                        text = rememberSaveable { mutableStateOf("") }
                    }
                },
            )
        }
        settleOn("chat")
        val chatBefore = chat
        backStack.add(WorkspaceRoute())
        settleOn("editor")
        val editorBefore = editor
        text.value = "not saved yet"

        AppNavigation.openChat(backStack, "a")
        settleOn("chat")
        assertSame(chatBefore, chat)
        assertFalse(chat.closed || editorBefore.closed)

        AppNavigation.back(backStack) { error("closed the app") }
        settleOn("editor")
        assertEquals("not saved yet", text.value)
        assertSame(editorBefore, editor)
        activity.close()
        recomposer.cancel()
    }

    /** The screens drawn now: two while one moves over the other. */
    private val shown = mutableSetOf<String>()

    @Composable
    private fun On(name: String) = DisposableEffect(Unit) {
        shown += name
        onDispose { shown -= name }
    }

    // Frames of its own: Compose's main dispatcher is one for the whole process, and may still wait for an earlier test's frame.
    private val dispatcher = StandardTestDispatcher()
    private val frames = BroadcastFrameClock()
    private val recomposer = Recomposer(dispatcher + frames)
    private var now = 0L

    /** Draws two seconds of frames, past any move between screens; then only [screen] is there. */
    private fun settleOn(screen: String) {
        repeat(120) {
            Snapshot.sendApplyNotifications()
            dispatcher.scheduler.runCurrent()
            now += 16_000_000
            frames.sendFrame(now)
            dispatcher.scheduler.runCurrent()
            ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
        }
        assertEquals(setOf(screen), shown)
    }
}
