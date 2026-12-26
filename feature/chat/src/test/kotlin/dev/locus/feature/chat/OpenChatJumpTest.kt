package dev.locus.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.feature.chat.agents.ExternalChatActions
import dev.locus.feature.chat.agents.ExternalChatHeader
import dev.locus.feature.chat.agents.ExternalChatScreen
import dev.locus.feature.chat.agents.ExternalChrome
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

/** A chat that is open already is asked for a message (a search result picked on home): its screen stays and jumps, each time. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h640dp-mdpi")
class OpenChatJumpTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)
    private var target by mutableStateOf<String?>(null)
    private var ask by mutableIntStateOf(0)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private fun askFor(message: String) {
        compose.runOnIdle {
            target = message
            ask++
        }
        compose.waitForIdle()
    }

    private fun jumpsTwice() {
        askFor("u3")
        compose.onNodeWithText("Question 3.").assertIsDisplayed()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst().performScrollToIndex(LAST)
        compose.onNodeWithText("Question 3.").assertDoesNotExist()
        askFor("u3")
        compose.onNodeWithText("Question 3.").assertIsDisplayed()
    }

    @Test
    fun `a Locus chat jumps to the message, and to the same one again`() {
        val state = Fx.state((0..LAST).map { ChatItem.User("u$it", "Question $it.") })
        host.show {
            ChatScreen(state, onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {}, focusMessageId = target, focusAsk = ask)
        }
        jumpsTwice()
    }

    @Test
    fun `a message on another branch is switched to each time it's asked for`() {
        val branches = mapOf("u1" to "Question.", "elsewhere" to "Another question.")
        var branch by mutableStateOf("u1")
        val switched = mutableListOf<String>()
        host.show {
            ChatScreen(
                Fx.state(listOf(ChatItem.User(branch, branches.getValue(branch)))),
                onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
                branches = BranchActions(switchTo = { switched += it; branch = it }), focusMessageId = target, focusAsk = ask,
            )
        }
        repeat(2) {
            askFor("elsewhere")
            compose.onNodeWithText("Another question.").assertIsDisplayed()
            compose.runOnIdle { branch = "u1" }
        }
        assertEquals(listOf("elsewhere", "elsewhere"), switched)
    }

    @Test
    fun `a coding agent's chat jumps too`() {
        val header = ExternalChatHeader("Port the API", AgentCatalog.builtIn.first { it.id == "claude-acp" }, ExternalWhere.Phone(""))
        val items = (0..LAST).map { ExternalItem.User("u$it", "Question $it.", at = 0L) }
        val state = ExternalChatState(phase = ExternalPhase.Ready, transcript = ExternalTranscript(items = items))
        host.show { ExternalChatScreen(header, true, state, emptyMap(), null, ExternalChatActions(), chrome = ExternalChrome(focusMessageId = target, focusAsk = ask)) }
        jumpsTwice()
    }

    @Test
    fun `a chat asked while it's under other screens hears of it when it's back, and never on arrival`() {
        var heard = 0
        var shown by mutableStateOf(true)
        ask = 4
        host.show {
            val screens = rememberSaveableStateHolder()
            if (shown) screens.SaveableStateProvider("chat") { OnFocusAsked(ask) { heard++ } }
        }
        assertEquals(0, heard)
        compose.runOnIdle { shown = false }
        askFor("m")
        assertEquals(0, heard)
        compose.runOnIdle { shown = true }
        compose.waitForIdle()
        assertEquals(1, heard)
    }

    private companion object {
        const val LAST = 40
    }
}
