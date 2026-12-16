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
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalUnsent
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.LocusTheme
import dev.locus.feature.chat.ChangeActions
import dev.locus.feature.chat.LinkContext
import dev.locus.feature.chat.rememberReadAloud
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

    @Test
    fun `a streamed chunk recomposes no row but the live reply`() {
        // A short chat, so every row is on screen (and composed) while the reply streams.
        val state = mutableStateOf(streaming("Porting", before = 2))
        val counts = HashMap<String, Int>()
        lateinit var list: LazyListState
        setContent {
            LocusTheme {
                list = rememberLazyListState()
                // As the view model's flows: the screen's state changes only when a row does, not per chunk.
                val screen by remember { derivedStateOf { state.value.forScreen() } }
                val rows = remember(screen) { externalRows(screen, emptyMap()) }
                val parts = TranscriptParts(
                    "Claude Code", ChangeActions(), TranscriptExtras(emptyMap(), ExternalToolActions()), rememberReadAloud(),
                    LinkContext(), streamed = { state.value.streamingText }, terminals = { emptyMap() },
                )
                Box(Modifier.height(800.dp)) {
                    Transcript(rows, list, parts, 0.dp, 0.dp) { row ->
                        SideEffect { counts[row.key] = (counts[row.key] ?: 0) + 1 }
                        TranscriptLine(row, parts)
                    }
                }
            }
        }
        val before = HashMap(counts)
        listOf(" the", " routes", " to", " Hono.").forEach { chunk ->
            compose.runOnIdle { state.value = state.value.copy(transcript = state.value.transcript.copy(items = state.value.transcript.items.dropLast(1) + ExternalItem.Agent("live", (state.value.transcript.items.last() as ExternalItem.Agent).text + chunk))) }
            compose.waitForIdle()
        }
        // The reply shows what streamed in (the streaming renderer may keep appended pieces apart until the turn ends)…
        compose.onNodeWithText("Hono.", substring = true, useUnmergedTree = true).assertIsDisplayed()
        // …and no row was drawn again for it: the live reply reads the stream itself.
        assertEquals(before, counts, "rows recomposed per chunk")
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
        val state = ExternalChatState(phase = ExternalPhase.Ready, transcript = t, unsent = ExternalUnsent("u0", "Fix the flaky test", "Fix the flaky test"))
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
    fun `while the agent works the box says when the next message can go`() {
        val state = streaming("Porting")
        setContent { LocusTheme { ExternalChatScreen(header, true, state, emptyMap(), null, ExternalChatActions()) } }
        compose.onNodeWithText("${claude.name} is working. Your next message can go when it's done.").assertExists()
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTextCount(text: String) =
        onAllNodes(androidx.compose.ui.test.hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size
}
