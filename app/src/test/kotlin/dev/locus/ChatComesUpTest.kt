package dev.locus

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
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
        var shown = ""
        lateinit var chat: Kept
        lateinit var editor: Kept
        lateinit var text: MutableState<String>
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activity.get().setContent {
            NavDisplay(
                backStack,
                onBack = {},
                entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
                entryProvider = entryProvider {
                    entry<ConversationsRoute> { shown = "home" }
                    entry<ChatRoute> {
                        shown = "chat"
                        chat = viewModel()
                    }
                    entry<WorkspaceRoute> {
                        shown = "editor"
                        editor = viewModel()
                        text = rememberSaveable { mutableStateOf("") }
                    }
                },
            )
        }
        settle()
        val chatBefore = chat
        backStack.add(WorkspaceRoute())
        settle()
        assertEquals("editor", shown)
        val editorBefore = editor
        text.value = "not saved yet"
        settle()

        AppNavigation.openChat(backStack, "a")
        settle()
        assertEquals("chat", shown)
        assertSame(chatBefore, chat)
        assertFalse(chat.closed || editorBefore.closed)

        AppNavigation.back(backStack) { error("closed the app") }
        settle()
        assertEquals("editor", shown)
        assertEquals("not saved yet", text.value)
        assertSame(editorBefore, editor)
        activity.close()
    }

    private fun settle() = ShadowLooper.idleMainLooper(2, java.util.concurrent.TimeUnit.SECONDS)
}
