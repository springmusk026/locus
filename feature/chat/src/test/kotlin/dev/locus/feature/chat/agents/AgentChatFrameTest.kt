package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.robolectric.Shadows.shadowOf
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalUnsent
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.LocusTheme
import dev.locus.feature.chat.ChangeActions
import dev.locus.feature.chat.LinkContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.runtime.collectAsState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The agent chat in the shared frame (docs/design/unified-agent-chats.md, "One frame"): a streamed chunk redraws the
 * live reply and nothing else, the list follows the reply, and a message that didn't go can be sent again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgentChatFrameTest {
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

    private fun setContent(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent(content = content) }
        compose.waitForIdle()
    }

    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val header = ExternalChatHeader("Port the API", claude, ExternalWhere.Phone("projects/garden-app"))

    /** A turn far down a long chat, its reply being written. */
    private fun streaming(text: String, before: Int = 30): ExternalChatState {
        val earlier = (0 until before).flatMap { i -> listOf(ExternalItem.User("u$i", "Question $i", 0), ExternalItem.Agent("a$i", "Answer $i")) }
        val items = earlier + listOf(
            ExternalItem.User("u99", "Now port the routes", 0),
            ExternalItem.Tool("c99", AcpToolCall("t", "Read app.ts", AcpToolKind.READ, AcpToolStatus.COMPLETED)),
            ExternalItem.Agent("live", text),
        )
        return ExternalChatState(phase = ExternalPhase.Working(0), transcript = ExternalTranscript(items = items, next = items.size))
    }

    /**
     * The real screen on the view model's own flows ([ExternalScreenFlows]), fed [state]; [counts] gets a count per
     * row key, and per live part ([LIVE_REPLY], a live thought), each time it's drawn.
     */
    private fun showOnFlows(state: MutableStateFlow<ExternalChatState>, counts: MutableMap<String, Int>) {
        val flows = ExternalScreenFlows(state, CoroutineScope(Dispatchers.Unconfined), work = Dispatchers.Unconfined)
        setContent {
            LocusTheme {
                val screen by flows.screen.collectAsState()
                val streamed = flows.streamed.collectAsState()
                val steps = flows.liveSteps.collectAsState()
                val terminals = flows.terminals.collectAsState()
                ExternalChatScreen(
                    header, true, screen, emptyMap(), null, ExternalChatActions(),
                    streamingText = { streamed.value }, terminals = { terminals.value }, liveSteps = { steps.value },
                    rowProbe = { key -> counts[key] = (counts[key] ?: 0) + 1 },
                )
            }
        }
    }

    private fun MutableStateFlow<ExternalChatState>.grow(chunk: String) {
        val items = value.transcript.items
        val last = items.last()
        val grown = when (last) {
            is ExternalItem.Agent -> last.copy(text = last.text + chunk)
            is ExternalItem.Thought -> last.copy(text = last.text + chunk)
            else -> error("nothing live")
        }
        value = value.copy(transcript = value.transcript.copy(items = items.dropLast(1) + grown))
    }

    @Test
    fun `a chat is said by the name it opened with, and a rename isn't said again`() {
        var title by mutableStateOf("New chat")
        setContent { LocusTheme { ExternalChatScreen(header.copy(title = title), true, streaming("Done", before = 1), emptyMap(), null, ExternalChatActions()) } }
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "New chat")).assertExists()
        scenario!!.onActivity { title = "Port the API" }
        compose.waitForIdle()
        compose.onNodeWithText("Port the API").assertExists()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "New chat")).assertExists()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Port the API")).assertDoesNotExist()
    }

    @Test
    fun `a streamed chunk recomposes no row but the live reply`() {
        // A short chat, so every row is on screen (and composed) while the reply streams.
        val state = MutableStateFlow(streaming("Porting", before = 2))
        val counts = HashMap<String, Int>()
        showOnFlows(state, counts)
        val rowsBefore = counts.filterKeys { it != LIVE_REPLY }
        val liveBefore = counts[LIVE_REPLY] ?: 0
        assertTrue(rowsBefore.size >= 5, "every row was drawn: $rowsBefore")
        listOf(" the", " routes", " to", " Hono.").forEach { chunk ->
            compose.runOnIdle { state.grow(chunk) }
            compose.waitForIdle()
        }
        // Streamed text is added at most every 48 ms, so the last chunk may still be waiting for its turn.
        compose.mainClock.advanceTimeBy(100)
        compose.waitForIdle()
        // The reply shows what streamed in (the streaming renderer may keep appended pieces apart until the turn ends)…
        compose.onNodeWithText("Hono.", substring = true, useUnmergedTree = true).assertIsDisplayed()
        // …it was drawn again for the chunks, and no row was: the live reply reads the stream itself.
        assertTrue((counts[LIVE_REPLY] ?: 0) > liveBefore, "the live reply redrew")
        assertEquals(rowsBefore, counts.filterKeys { it != LIVE_REPLY }, "rows recomposed per chunk")
    }

    @Test
    fun `a thought being written recomposes only itself`() {
        val items = listOf(ExternalItem.User("u0", "Port the routes", 0), ExternalItem.Agent("a1", "On it."), ExternalItem.Thought("t2", "Looking at"))
        val state = MutableStateFlow(ExternalChatState(phase = ExternalPhase.Working(0), transcript = ExternalTranscript(items = items, next = items.size)))
        val counts = HashMap<String, Int>()
        showOnFlows(state, counts)
        val before = HashMap(counts)
        assertTrue(before.isNotEmpty())
        listOf(" the", " router", " first").forEach { chunk ->
            compose.runOnIdle { state.grow(chunk) }
            compose.waitForIdle()
        }
        assertTrue((counts[LIVE_THOUGHT + "t2"] ?: 0) > (before[LIVE_THOUGHT + "t2"] ?: 0), "the thought redrew")
        assertEquals(before.filterKeys { !it.startsWith(LIVE_THOUGHT) }, counts.filterKeys { !it.startsWith(LIVE_THOUGHT) }, "rows recomposed per chunk")
    }

    @Test
    fun `the transcript follows a streaming reply to its end`() {
        val state = mutableStateOf(streaming("Porting"))
        setContent { LocusTheme { ExternalChatScreen(header, true, state.value, emptyMap(), null, ExternalChatActions()) } }
        compose.waitForIdle()
        val long = (1..60).joinToString("\n\n") { "Paragraph $it of the plan." }
        compose.runOnIdle { state.value = streaming(long) }
        compose.waitForIdle()
        compose.onNodeWithText("Paragraph 60 of the plan.", substring = true).assertIsDisplayed()
    }

    @Test
    fun `a message that didn't reach the agent is marked and can be sent again or taken back`() {
        var resent = 0
        val t = ExternalTranscript().user("Fix the flaky test", 0)
        val state = ExternalChatState(phase = ExternalPhase.Ready, transcript = t, unsent = ExternalUnsent(listOf("u0"), "Fix the flaky test"))
        val actions = ExternalChatActions(unsent = UnsentActions(onResend = { resent++ }, onDiscard = { "Fix the flaky test" }))
        setContent { LocusTheme { ExternalChatScreen(header, true, state, emptyMap(), null, actions) } }
        compose.onNodeWithText("Not sent").assertIsDisplayed()
        compose.onNodeWithText("Your message didn't reach ${claude.name}.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Send").performClick()
        assertEquals(1, resent)
        // Discard puts the text back in the (empty) box.
        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithTextCount("Fix the flaky test") >= 2)
    }

    @Test
    fun `while the agent works the box says a message sent now goes when it is done`() {
        val state = streaming("Porting")
        setContent { LocusTheme { ExternalChatScreen(header, true, state, emptyMap(), null, ExternalChatActions()) } }
        compose.onNodeWithText("${claude.name} is working. Messages you send now go when it's done.").assertExists()
    }

    @Test
    fun `while the agent waits for an answer the box keeps to its short hint`() {
        val ask = ExternalPermission(1, AcpToolCall("t1", "npm install", AcpToolKind.EXECUTE), emptyList())
        setContent { LocusTheme { ExternalChatScreen(header, true, streaming("Porting").copy(permissions = listOf(ask)), emptyMap(), null, ExternalChatActions()) } }
        compose.onNodeWithText("Message ${claude.name}").assertExists()
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTextCount(text: String) =
        onAllNodes(androidx.compose.ui.test.hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size

    @Test
    fun `words given back go after what's typed, also when they came while the screen was closed`() {
        val draft = mutableStateOf(AgentDraft())
        val content = @Composable { LocusTheme { ExternalChatScreen(header, true, ExternalChatState(phase = ExternalPhase.Ready), emptyMap(), null, ExternalChatActions(), initialText = "Half a thought", draft = draft.value) } }
        setContent(content)
        val done = mutableListOf<String>()
        compose.runOnIdle { draft.value = AgentDraft(returned = "Ship it", onReturned = { done += it; draft.value = AgentDraft() }) }
        compose.onNodeWithText("Half a thought\n\nShip it").assertExists()
        assertEquals(listOf("Ship it"), done)

        // Android restores the box as it was; the saved draft has more.
        draft.value = AgentDraft(saved = "Half a thought\n\nShip it\n\nAnd tag it")
        scenario!!.recreate().onActivity { it.setContent(content = content) }
        compose.waitForIdle()
        compose.onNodeWithText("Half a thought\n\nShip it\n\nAnd tag it").assertExists()
    }

    @Test
    fun `words given back while a queued message is edited wait with the box's text, once, also on a new screen`() {
        val queued = dev.locus.core.data.acp.ExternalQueued("q1", "Then the docs", 0)
        val saved = mutableListOf<String>()
        val draft = mutableStateOf(AgentDraft())
        val state = streaming("Porting", before = 1).copy(queue = listOf(queued))
        val content = @Composable { LocusTheme { ExternalChatScreen(header, true, state, emptyMap(), null, ExternalChatActions(onDraftChange = { saved += it }), initialText = "Half a thought", draft = draft.value) } }
        setContent(content)
        compose.onNodeWithText("Edit", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        // The edit's words are the queued message's: the box's own text stays the draft.
        assertEquals("Half a thought", saved.last())
        compose.runOnIdle { draft.value = AgentDraft(returned = "Ship it", onReturned = { draft.value = AgentDraft() }) }
        compose.waitForIdle()
        assertEquals("Half a thought\n\nShip it", saved.last())
        repeat(2) {
            draft.value = AgentDraft(saved = saved.last())
            scenario!!.recreate().onActivity { it.setContent(content = content) }
            compose.waitForIdle()
        }
        compose.onNodeWithContentDescription("Stop editing").performClick()
        compose.onNodeWithText("Half a thought\n\nShip it").assertExists()
        assertEquals("Half a thought\n\nShip it", saved.last())
    }
}
