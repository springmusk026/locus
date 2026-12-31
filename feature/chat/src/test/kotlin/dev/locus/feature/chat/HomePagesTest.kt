package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.Waiting
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.Conversation
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** All chats is a page over Home (docs/design/design-system.md, "Page motion"): Home keeps its place under it, and the back gesture peeks at it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class HomePagesTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val now = System.currentTimeMillis()
    private val rows = (1..12).map { i ->
        ConversationRow(Conversation("c$i", "Chat number $i", "a", "", now - 3_600_000, now - 60_000L * i), running = false, needsApproval = false, providerName = "Anthropic")
    }
    private var state by mutableStateOf(ConversationsUiState.Ready(rows = rows, hasProvider = true))
    private var feed by mutableStateOf(NeedsYouFeed())
    private val actions = HomeActions(
        onStart = {}, onNewChat = {}, onOpenConversation = {}, onOpenMessage = { _, _ -> }, onDelete = {}, onPin = { _, _ -> },
        onRename = { _, _ -> },
        // As the view model does: a search narrows the one list both pages read.
        onSearch = { q -> state = state.copy(query = q, rows = if (q.isNullOrBlank()) rows else rows.filter { q in it.conversation.title }) },
        onOpenSettings = {}, onOpenLibrary = {}, onOpenTasks = {}, onOpenWorkspace = {},
        onOpenActivity = {}, onOpenAnalytics = {},
    )

    @Before
    fun show() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent(content = home)
        }
        compose.waitForIdle()
    }

    private val home: @Composable () -> Unit = { LocusTheme(darkTheme = false) { ConversationsScreen(state, actions, now = now, needsYou = feed) } }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun back(step: (OnBackPressedDispatcher) -> Unit) {
        scenario!!.onActivity { step(it.onBackPressedDispatcher) }
        compose.waitForIdle()
    }

    private fun event(progress: Float) = BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    private fun allChatsRow() = compose.onNodeWithText("All chats").getUnclippedBoundsInRoot().top

    @Test
    fun `Home is where it was left after All chats`() {
        val atTheTop = allChatsRow()
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp(startY = height * 0.6f, endY = height * 0.3f) }
        compose.waitForIdle()
        val left = allChatsRow()
        assertTrue(left < atTheTop, "Home scrolls: $left, from $atTheTop")
        compose.onNodeWithText("All chats").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Chats").assertExists()
        back { it.onBackPressed() }
        compose.onNodeWithText("Locus").assertExists()
        assertEquals(left, allChatsRow())
    }

    @Test
    fun `Home at its top stays there when a chat starts and ends working, and otherwise keeps its place`() {
        fun working(on: Boolean) {
            state = state.copy(rows = rows.mapIndexed { i, row -> if (i == 0) row.copy(running = on) else row })
            compose.waitForIdle()
        }
        fun projects() = compose.onNodeWithText("Projects").getUnclippedBoundsInRoot().top
        val atTheTop = projects()
        working(true)
        assertTrue(projects() > atTheTop, "the working chat's card shows on top")
        working(false)
        assertEquals(atTheTop, projects())

        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp(startY = height * 0.6f, endY = height * 0.3f) }
        compose.waitForIdle()
        val left = allChatsRow()
        working(true)
        assertEquals(left, allChatsRow(), "nothing moves under someone reading further down")
    }

    @Test
    fun `the back gesture peeks at Home, without a search's results, and cancelling stays in All chats`() {
        compose.onNodeWithContentDescription("Search chats").performClick()
        compose.waitForIdle()
        scenario!!.onActivity { actions.onSearch("number 12") }
        compose.waitForIdle()
        compose.onNodeWithText("Chat number 1").assertDoesNotExist()
        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.4f)) }
        compose.onNodeWithText("Chats").assertExists()
        compose.onNodeWithText("Locus").assertExists()
        compose.onNodeWithText("Chat number 1").assertExists()
        back { it.dispatchOnBackCancelled() }
        compose.onNodeWithText("Chat number 1").assertDoesNotExist()
        compose.onNodeWithText("Chat number 12").assertExists()
    }

    @Test
    fun `recreated with a search open, the back gesture doesn't show the matches as Home`() {
        compose.onNodeWithContentDescription("Search chats").performClick()
        compose.waitForIdle()
        scenario!!.onActivity { actions.onSearch("number 12") }
        scenario!!.recreate().onActivity { it.setContent(content = home) }
        compose.waitForIdle()
        compose.onNodeWithText("Chat number 12").assertExists()
        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.4f)) }
        assertEquals(1, compose.onAllNodesWithText("Chat number 12").fetchSemanticsNodes().size, "in All chats only")
        back { it.onBackPressed() }
        compose.onNodeWithText("Chat number 1").assertExists()
    }

    @Test
    fun `what needs the user comes before the doors, counted, and its chat isn't listed again`() {
        fun top(text: String) = compose.onNodeWithText(text).getUnclippedBoundsInRoot().top
        fun asks(i: Int) = Waiting.Question(UserQuestion("c$i", "q$i", "Which one?"), "Chat number $i", redacted = false, since = now)
        feed = NeedsYouFeed(waiting = listOf(asks(1), asks(2)))
        compose.waitForIdle()
        compose.onNodeWithText("2 things need you").assertIsDisplayed()
        assertTrue(top("Chat number 1") < top("Tasks"), "asked first")
        assertEquals(1, compose.onAllNodesWithText("Chat number 1").fetchSemanticsNodes().size, "told once")
        feed = NeedsYouFeed()
        compose.waitForIdle()
        assertTrue(top("Chat number 1") > top("Tasks"), "answered: back among the chats")
    }

    @Test
    fun `rows name the provider once there's more than one`() {
        // A chat Home doesn't list is no reason to name one.
        state = state.copy(rows = rows.dropLast(1) + rows.last().copy(providerName = "OpenRouter"))
        compose.waitForIdle()
        compose.onNodeWithText("Anthropic", substring = true).assertDoesNotExist()
        state = state.copy(rows = listOf(rows[0], rows[1].copy(providerName = "OpenRouter")))
        compose.waitForIdle()
        compose.onNodeWithText("Anthropic", substring = true).assertExists()
        compose.onNodeWithText("OpenRouter", substring = true).assertExists()
    }
}
