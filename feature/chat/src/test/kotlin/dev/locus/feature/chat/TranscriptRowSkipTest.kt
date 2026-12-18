package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.RunState
import dev.locus.core.designsystem.LocusTheme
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
 * A state change the transcript's rows don't show (the meters, the tool running, the progress line) recomposes no
 * row: the rows get only what they read, and the same action bundles (docs/design/transcript-reads.md).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranscriptRowSkipTest {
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

    private val items = listOf(
        ChatItem.User("u1", "Fix the checkout tests"),
        ChatItem.Assistant("a1", "The total was rounded twice; I fixed it."),
        ChatItem.User("u2", "Now run them again"),
        ChatItem.ToolCall("c1", "run_command", """{"command":"npm test"}""", null),
    )

    /** The screen as [ChatRoute] calls it: action bundles that stay the same across its recompositions. */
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
    fun `a run's meters, tool and progress changing recompose no message row`() {
        val state = mutableStateOf(Fx.state(items, run = RunState(running = true, progress = "Running npm test")))
        val counts = HashMap<String, Int>()
        setContent {
            LocusTheme {
                CompositionLocalProvider(LocalTranscriptRowProbe provides { key -> counts[key] = (counts[key] ?: 0) + 1 }) { Screen(state.value) }
            }
        }
        val before = HashMap(counts)
        assertTrue(before.keys.containsAll(listOf("u1", "a1", "u2")), "rows drawn: $before")
        // What changes many times during a run, none of it shown by a message row.
        repeat(EMISSIONS) { i ->
            compose.runOnIdle {
                val s = state.value
                state.value = s.copy(
                    tokens = s.tokens.copy(context = s.tokens.context + 1_000),
                    run = s.run.copy(activeTool = if (i % 2 == 0) "run_command" else null, progress = "Step $i"),
                )
            }
            compose.waitForIdle()
        }
        val rows = listOf("u1", "a1", "u2")
        val recomposed = rows.sumOf { (counts[it] ?: 0) - (before[it] ?: 0) }
        println("message rows recomposed over $EMISSIONS emissions: $recomposed")
        assertEquals(rows.associateWith { before[it] }, rows.associateWith { counts[it] }, "rows recomposed")

        // What a row does show still reaches it: a message's history menu, and the run ending.
        compose.runOnIdle { state.value = state.value.copy(messageActions = mapOf("u1" to MessageActions(summariseCount = 3))) }
        compose.waitForIdle()
        assertTrue(counts.getValue("u1") > before.getValue("u1"), "u1 shows its new menu")
        assertEquals(before["a1"], counts["a1"], "a1's menu didn't change")
        compose.runOnIdle { state.value = state.value.copy(run = state.value.run.copy(running = false)) }
        compose.waitForIdle()
        assertTrue(counts.getValue("a1") > before.getValue("a1"), "a1 shows its branch actions again")
    }

    private companion object {
        const val EMISSIONS = 6
    }
}
