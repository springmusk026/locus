package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.data.agent.RunState
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ToolRisk
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The open chat's polite status line (#664), through the real chat screen: what TalkBack reads, and when. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ChatStatusRegionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var stops = 0

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private val asked = listOf(ChatItem.User("u1", "Fix the checkout tests"), ChatItem.Assistant("a1", "Looking."))
    private val replied = asked + listOf(ChatItem.User("u2", "Run them"), ChatItem.Assistant("a2", "All green."))

    private fun show(initial: ChatUiState): MutableState<ChatUiState> {
        val state = mutableStateOf(initial)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { Screen(state.value) } }
        }
        compose.waitForIdle()
        return state
    }

    private val silent = mutableStateOf(false)

    @Composable
    private fun Screen(state: ChatUiState) {
        ChatScreen(state = state, onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = { stops++ }, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {}, modelSilent = silent.value)
    }

    @Test
    fun `a silent on-device model is said and shown with Stop, and leaves with the run`() {
        val state = show(Fx.state(asked, run = RunState(running = true)))
        compose.runOnIdle { silent.value = true }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("No reply from the model yet").assertExists()
        compose.onNodeWithText("No reply from the model yet").assertExists()
        compose.onNodeWithText("Switch model").assertExists()
        compose.onNodeWithText("Stop").performClick()
        assertEquals(1, stops)
        update(state) { it.copy(run = RunState()) }
        compose.onNodeWithText("No reply from the model yet").assertDoesNotExist()
    }

    private fun update(state: MutableState<ChatUiState>, change: (ChatUiState) -> ChatUiState) {
        compose.runOnIdle { state.value = change(state.value) }
        compose.waitForIdle()
    }

    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    /** What the polite status nodes say now (empty while nothing was announced). */
    private fun spoken(): List<String> =
        compose.onAllNodes(polite and SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription), useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            .filter { it in STATUS_WORDS || it.startsWith("Locus needs your approval") || it.startsWith("Run failed") }

    /** The polite node saying [text]: it must keep a size, or it leaves the accessibility tree. */
    private fun assertStatusNode(text: String) {
        val node = compose.onNode(polite and SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(text)), useUnmergedTree = true)
            .fetchSemanticsNode()
        assertTrue(node.size.width > 0 && node.size.height > 0, "the status node has a size")
    }

    @Test
    fun `opening a chat that waits on an approval says nothing`() {
        show(Fx.state(asked, run = RunState(approvals = listOf(approval("t0")))))
        assertEquals(emptyList(), spoken(), "the approval the chat opened with is not news")
    }

    @Test
    fun `a run ending with a new reply says Reply ready, and a second reply says it again`() {
        val state = show(Fx.state(asked, run = RunState(running = true)))
        assertEquals(emptyList(), spoken())
        update(state) { it.copy(items = replied, rows = groupSteps(replied), run = RunState()) }
        assertEquals(listOf("Reply ready"), spoken())
        assertStatusNode("Reply ready")
        val before = describedNode()

        update(state) { it.copy(run = RunState(running = true)) }
        val third = replied + listOf(ChatItem.User("u3", "Thanks"), ChatItem.Assistant("a3", "You're welcome."))
        update(state) { it.copy(items = third, rows = groupSteps(third), run = RunState()) }
        assertEquals(listOf("Reply ready"), spoken())
        // The same words on the other node: new content there, so TalkBack reads it again.
        assertTrue(describedNode() != before, "the second Reply ready is a change TalkBack hears")
    }

    @Test
    fun `a new approval and a failure are announced`() {
        val state = show(Fx.state(asked, run = RunState(running = true)))
        update(state) { it.copy(run = RunState(running = true, approvals = listOf(approval("t1")))) }
        assertEquals(listOf("Locus needs your approval: Run: npm test"), spoken())
        assertStatusNode("Locus needs your approval: Run: npm test")
        update(state) { it.copy(run = RunState(error = "Couldn't reach the provider.")) }
        val failed = spoken().single()
        assertTrue(failed.startsWith("Run failed: ") && "provider" in failed, failed)
    }

    @Test
    fun `Stop in the composer says Stopped when the run ends, not Reply ready`() {
        val state = show(Fx.state(asked, run = RunState(running = true)))
        compose.onNodeWithContentDescription("Stop").performClick()
        compose.waitForIdle()
        assertEquals(1, stops)
        update(state) { it.copy(items = replied, rows = groupSteps(replied), run = RunState()) }
        assertEquals(listOf("Stopped"), spoken())
    }

    @Test
    fun `an error and then the run's end, as two updates, say Run failed and not Reply ready`() {
        val state = show(Fx.state(asked, run = RunState(running = true)))
        val interim = asked + listOf(ChatItem.User("u2", "Run them"), ChatItem.Assistant("a2", "Let me check the logs."))
        update(state) { it.copy(items = interim, rows = groupSteps(interim), run = RunState(running = true, error = "Couldn't reach the provider.")) }
        update(state) { it.copy(run = it.run.copy(running = false)) }
        val said = spoken().single()
        assertTrue(said.startsWith("Run failed: "), said)
    }

    @Test
    fun `Stop on the budget card says Stopped when the run ends`() {
        var answers = listOf<Boolean>()
        val pause = dev.locus.core.data.agent.BudgetPause(dev.locus.core.agent.BudgetLimit.TOKENS, "Paused: reached the budget.")
        val state = mutableStateOf(Fx.state(asked, run = RunState(running = true)))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    ChatScreen(
                        state = state.value, onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
                        controls = androidx.compose.runtime.remember { ChatControlActions(answerBudget = { go -> answers = answers + go }) },
                    )
                }
            }
        }
        compose.waitForIdle()
        update(state) { it.copy(run = RunState(running = true, budgetPause = pause)) }
        // A card takes an answer once it has stood still.
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("Stop").performClick()
        compose.waitForIdle()
        assertEquals(listOf(false), answers)
        update(state) { it.copy(items = replied, rows = groupSteps(replied), run = RunState()) }
        assertEquals(listOf("Stopped"), spoken())
    }

    @Test
    fun `a line is emptied after a while, and an older line's timer doesn't empty a newer one`() {
        val state = show(Fx.state(asked, run = RunState(running = true)))
        update(state) { it.copy(run = RunState(running = true, approvals = listOf(approval("t1")))) }
        assertEquals(listOf("Locus needs your approval: Run: npm test"), spoken())
        // From here the clock moves only when the test moves it.
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(STATUS_CLEAR_MS - 1_000)
        assertEquals(listOf("Locus needs your approval: Run: npm test"), spoken(), "still there before the timeout")
        compose.runOnIdle { state.value = state.value.copy(run = RunState(running = true, questions = listOf(question("q1")))) }
        framesUntil { spoken() == listOf("Question from Locus") }
        // Past the first line's timeout, not the second's.
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals(listOf("Question from Locus"), spoken(), "the newer line outlives the older line's timer")
        compose.mainClock.advanceTimeBy(STATUS_CLEAR_MS)
        assertEquals(emptyList(), spoken(), "read, then gone")
        val described = compose.onAllNodes(polite and SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription), useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue(described.none { it.size.width <= 1 && it.size.height <= 1 }, "no invisible node left for swiping to")
    }

    /** With the clock held: one frame at a time until [done], so the test knows when a line landed. */
    private fun framesUntil(done: () -> Boolean) {
        repeat(MAX_FRAMES) {
            if (done()) return
            compose.mainClock.advanceTimeByFrame()
        }
        assertTrue(done(), "not within $MAX_FRAMES frames")
    }

    private fun question(callId: String) = dev.locus.core.agent.tools.UserQuestion(chatId = "c", callId = callId, question = "Which branch?")

    private fun describedNode(): Int = compose.onAllNodes(polite and SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription), useUnmergedTree = true)
        .fetchSemanticsNodes().first { it.config[SemanticsProperties.ContentDescription].any { d -> d in STATUS_WORDS } }.id

    private fun approval(callId: String) = ApprovalRequest(
        conversationId = "c",
        callId = callId,
        toolName = "run_command",
        risk = ToolRisk.EXECUTE,
        summary = "Run: npm test",
        argumentsJson = """{"command":"npm test"}""",
    )

    private companion object {
        const val MAX_FRAMES = 30
        val STATUS_WORDS = setOf("Reply ready", "Question from Locus", "Stopped", "Paused at the task budget")
    }
}
