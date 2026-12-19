package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.shortcuts.PinRequest
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Conversation
import dev.locus.core.model.ImportedChats
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** "Add to home screen" in a chat's menu (docs/design/android-bridge.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class HomeShortcutMenuTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable ColumnScope.() -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { Column { content() } } }
        }
        compose.waitForIdle()
    }

    private fun row(id: String = "c1", title: String = "Trip to Lisbon", parent: String? = null) =
        ConversationRow(Conversation(id, title, "a", "", 0, 1, parentConversationId = parent), running = false, needsApproval = false)

    private fun actions(shortcut: HomeShortcut?) =
        RowActions(open = {}, openAt = { _, _ -> }, pin = {}, rename = {}, delete = {}, homeShortcut = shortcut)

    @Test
    fun `the row's menu asks the launcher for that chat and closes`() {
        val asked = mutableListOf<String>()
        var closed = 0
        val shortcut = HomeShortcut(supported = { true }, add = { id, done -> asked += id; done(PinRequest.ASKED) })
        show { ChatRowMenuItems(row(), actions(shortcut), close = { closed++ }) }
        compose.onNodeWithText("Add to home screen").performClick()
        compose.waitForIdle()
        assertEquals(listOf("c1"), asked)
        assertEquals(1, closed)
        // The launcher's own dialog confirms: nothing more is said.
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a refusal is said in a short message`() {
        val shortcut = HomeShortcut(supported = { true }, add = { _, done -> done(PinRequest.FAILED) })
        show { ChatRowMenuItems(row(), actions(shortcut), close = {}) }
        compose.onNodeWithText("Add to home screen").performClick()
        compose.waitForIdle()
        assertEquals("Couldn't add the chat to your home screen", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a launcher that can't take shortcuts greys the entry and says why`() {
        val asked = mutableListOf<String>()
        val shortcut = HomeShortcut(supported = { false }, add = { id, _ -> asked += id })
        show { ChatRowMenuItems(row(), actions(shortcut), close = {}) }
        compose.onNodeWithText("Add to home screen", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Your home screen app can't add shortcuts", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("Add to home screen")[0].assertIsNotEnabled()
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `imported archives, helpers and scheduled runs don't offer it`() {
        val shortcut = HomeShortcut(supported = { true }, add = { _, _ -> })
        show {
            ChatRowMenuItems(row(id = ImportedChats.chatId(ChatImportSource.CHATGPT, "x")), actions(shortcut), close = {})
            ChatRowMenuItems(row(parent = "c0"), actions(shortcut), close = {})
            ChatRowMenuItems(row(title = "Scheduled: digest · 1/1"), actions(shortcut), close = {})
            // Where the screen offers no home screen entry at all.
            ChatRowMenuItems(row(), actions(null), close = {})
        }
        compose.onAllNodesWithText("Add to home screen").assertCountEquals(0)
        // The rest of each menu is still there.
        compose.onAllNodesWithText("Delete").assertCountEquals(4)
    }

    @Test
    fun `what each answer from the launcher says`() {
        val res = context.resources
        assertNull(homeShortcutProblem(res, PinRequest.ASKED))
        assertEquals("Your home screen app can't add shortcuts", homeShortcutProblem(res, PinRequest.UNSUPPORTED))
        assertEquals("Couldn't add the chat to your home screen", homeShortcutProblem(res, PinRequest.FAILED))
        assertEquals("Couldn't add the chat to your home screen", homeShortcutProblem(res, PinRequest.NOT_OFFERED))
    }
}
