package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.Conversation
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Home with no model provider (#551): the chats, Needs you and agent chats stay, under a "Connect a model" card. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class HomeNoProviderUiTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    private val now = System.currentTimeMillis()
    private val actions = HomeActions(
        onStart = {}, onNewChat = {}, onOpenConversation = {}, onOpenMessage = { _, _ -> }, onDelete = {}, onPin = { _, _ -> },
        onRename = { _, _ -> }, onSearch = {}, onOpenSettings = {}, onOpenLibrary = {}, onOpenTasks = {}, onOpenWorkspace = {},
        onOpenActivity = {}, onOpenAnalytics = {},
    )
    private val rows = listOf(
        ConversationRow(Conversation("c1", "Plan a 3-day trip to Lisbon", "a", "", now - 3_600_000, now - 60_000), running = false, needsApproval = false, providerName = "Anthropic"),
        ConversationRow(
            Conversation("c2", "Fix the checkout tests", null, "", now - 3_600_000, now - 120_000),
            running = true, needsApproval = false, agent = RowAgent("codex", "Codex"),
        ),
    )
    private val noProvider = ConversationsUiState.Ready(rows = rows, hasProvider = false)

    @Test
    fun `the chats and agent chats stay on Home, under the Connect a model card`() {
        show { ConversationsScreen(noProvider, actions) }
        compose.onNodeWithText("Connect a model").assertExists()
        compose.onNodeWithText("Choose a model").assertExists()
        compose.onAllNodesWithText("Fix the checkout tests").assertCountEquals(1)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Plan a 3-day trip to Lisbon"))
        compose.onAllNodesWithText("Plan a 3-day trip to Lisbon").assertCountEquals(1)
        // No agents offered here: nothing could take a message, so no ask bar.
        compose.onAllNodesWithText("Ask Locus anything").assertCountEquals(0)
        compose.onAllNodesWithText("Ask a coding agent").assertCountEquals(0)
    }

    @Test
    fun `where coding agents are offered, the ask bar stays to start one`() {
        val agents = ComposerSettings(agents = AgentPickerData(home = true))
        show { ConversationsScreen(noProvider, actions, composer = HomeComposer(agents)) }
        compose.onNodeWithText("Ask a coding agent").assertExists()
        compose.onNodeWithText("Connect a model").assertExists()
    }
}
