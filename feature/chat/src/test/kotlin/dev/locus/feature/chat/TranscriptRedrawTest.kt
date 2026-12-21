package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.RunState
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.Part
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Work the transcript does again only when what it shows changed (#719): a steps card without the running
 * call skips as tools start and finish; the terminal log doesn't pick its runs again, or re-read their
 * arguments, on a state change it doesn't show; a saved reply scrolled back in isn't parsed or highlighted again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranscriptRedrawTest {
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
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme { content() } } }
        compose.waitForIdle()
    }

    private fun counter(counts: HashMap<String, Int>): (String) -> Unit = { key -> counts[key] = (counts[key] ?: 0) + 1 }

    private val finished = ChatItem.ToolCall("c1", "run_command", """{"command":"ls src"}""", Part.ToolResult("c1", "run_command", "main.kt"))
    private val running = ChatItem.ToolCall("c2", "run_command", """{"command":"ls build"}""", null)
    private val items = listOf(
        ChatItem.User("u1", "What's in src?"),
        finished,
        ChatItem.Assistant("a1", "One file, main.kt."),
        ChatItem.User("u2", "And in build?"),
        running,
    )

    @Composable
    private fun Screen(state: ChatUiState) {
        ChatScreen(
            state = state,
            onBack = {},
            onOpenBrowser = {},
            onSend = {},
            onStop = {},
            onAnswer = { _, _ -> },
            onDismissMessages = {},
            onResume = {},
            controls = remember { ChatControlActions() },
            branches = remember { BranchActions() },
            queue = remember { QueueActions() },
            history = remember { HistoryActions() },
            changes = remember { ChangeActions() },
            workflows = remember { WorkflowActions() },
            noted = remember { NotedActions() },
            onShowSent = remember { { _: String? -> } },
            sentKept = remember { { _: String -> true } },
        )
    }

    @Test
    fun `a steps card without the running call is not recomposed as the tool starts and stops`() {
        val state = mutableStateOf(Fx.state(items, run = RunState(running = true, activeTool = "run_command")))
        val counts = HashMap<String, Int>()
        setContent { CompositionLocalProvider(LocalTranscriptRowProbe provides counter(counts)) { Screen(state.value) } }
        val before = HashMap(counts)
        assertTrue(before.keys.containsAll(listOf("steps:c1", "steps:c2")), "steps cards drawn: $before")
        repeat(EMISSIONS) { i ->
            compose.runOnIdle { state.value = state.value.copy(run = state.value.run.copy(activeTool = if (i % 2 == 0) null else "run_command")) }
            compose.waitForIdle()
        }
        assertEquals(before["steps:c1"], counts["steps:c1"], "the finished card skipped every tool change")
        // The card with the running call still shows it starting and stopping.
        assertTrue(counts.getValue("steps:c2") >= before.getValue("steps:c2") + EMISSIONS, "running card: $counts")
    }

    @Test
    fun `the terminal log neither re-picks its runs nor re-reads their arguments on an unrelated change`() {
        val state = mutableStateOf(Fx.state(items, run = RunState(running = true, activeTool = "run_command")))
        val counts = HashMap<String, Int>()
        setContent {
            CompositionLocalProvider(LocalTerminalLogProbe provides counter(counts)) { TerminalLog(state.value, Modifier.fillMaxSize()) }
        }
        assertEquals(mapOf("runs" to 1, "line:c1" to 1, "line:c2" to 1), counts)
        repeat(EMISSIONS) { i ->
            compose.runOnIdle {
                val s = state.value
                state.value = s.copy(tokens = s.tokens.copy(context = s.tokens.context + 1_000), run = s.run.copy(progress = "Step $i"))
            }
            compose.waitForIdle()
        }
        assertEquals(mapOf("runs" to 1, "line:c1" to 1, "line:c2" to 1), counts, "nothing worked out again")
        // New items are picked again; the rows already shown keep their lines.
        compose.runOnIdle { state.value = state.value.copy(items = items + ChatItem.ToolCall("c3", "run_command", """{"command":"pwd"}""", null)) }
        compose.waitForIdle()
        assertEquals(mapOf("runs" to 2, "line:c1" to 1, "line:c2" to 1, "line:c3" to 1), counts)
    }

    @Test
    fun `a saved reply that leaves and comes back is parsed and highlighted once`() {
        val reply = "Run it with:\n\n```kotlin\nfun main() = println(\"once ${System.nanoTime()}\")\n```\n\nThat's **all**."
        var shown by mutableStateOf(true)
        var text by mutableStateOf(reply)
        val parsed = SavedMarkdown.computed
        val highlighted = SavedHighlights.computed
        setContent { Box { if (shown) AssistantMarkdown(text) } }
        assertEquals(parsed + 1, SavedMarkdown.computed, "parsed on first show")
        assertEquals(highlighted + 1, SavedHighlights.computed, "highlighted on first show")
        // Scrolled out of the list (its composition and remembered values gone) and back in.
        repeat(2) {
            compose.runOnIdle { shown = false }
            compose.waitForIdle()
            compose.runOnIdle { shown = true }
            compose.waitForIdle()
        }
        assertEquals(parsed + 1, SavedMarkdown.computed, "not parsed again")
        assertEquals(highlighted + 1, SavedHighlights.computed, "not highlighted again")
        // Other text (an edit, a regenerated reply) is parsed and highlighted afresh.
        compose.runOnIdle { text = reply.replace("once", "twice") }
        compose.waitForIdle()
        assertEquals(parsed + 2, SavedMarkdown.computed)
        assertEquals(highlighted + 2, SavedHighlights.computed)
    }

    private companion object {
        const val EMISSIONS = 4
    }
}
