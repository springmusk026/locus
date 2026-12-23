package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasSetTextAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.BudgetLimit
import dev.locus.core.agent.BudgetReached
import dev.locus.core.agent.LikelyCause
import dev.locus.core.agent.RunFailure
import dev.locus.core.data.agent.BudgetPause
import dev.locus.core.data.agent.QueuedMessage
import dev.locus.core.data.agent.RunNote
import dev.locus.core.data.agent.RunState
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.llm.LlmFailure
import dev.locus.core.ui.ProvideUsageLinks
import dev.locus.core.ui.UsageLinks
import dev.locus.core.ui.UsageTarget
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A chat's ways to Usage & limits (docs/design/usage-limits.md, "Ways in"): `/usage`, and its messages about limits. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h900dp-mdpi")
class ChatUsageTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val opened = mutableListOf<UsageTarget>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun failure(kind: LlmFailure, provider: String = "Anthropic") = RunFailure(
        provider = provider, model = "m", httpStatus = 429, errorCode = null, requestId = null, responseId = null, at = Fx.T0, rawBody = null, kind = kind,
        cause = if (kind == LlmFailure.QUOTA) LikelyCause.USAGE_LIMIT else LikelyCause.TRANSIENT,
    )

    private fun failed(kind: LlmFailure, provider: String = "Anthropic") = RunState(error = "$provider: no.", failure = failure(kind, provider))

    private fun show(state: ChatUiState) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    ProvideUsageLinks(UsageLinks({ t -> opened += t }, flowOf(null), { flowOf(null) }, { _, _, _ -> "" })) {
                        ChatScreen(
                            state = state, onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
                            // The `/` list shows where saved prompts are offered, as in the app.
                            prompts = ComposerPrompts(emptyList(), pick = { _, _, _ -> }, open = {}, insertion = null, consumed = {}),
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun tapUsage() = compose.onNodeWithText("Usage & limits").performClick()

    @Test
    fun `a limit's message links to the provider that refused, others don't`() {
        fun target(run: RunState) = Fx.state(Fx.conversation, run = run).limitTarget()
        assertEquals(UsageTarget("a"), target(failed(LlmFailure.QUOTA)))
        assertEquals(UsageTarget("a"), target(failed(LlmFailure.RATE_LIMIT)))
        // A backup model's own limit: that provider, not the chat's.
        assertEquals(UsageTarget("r"), target(failed(LlmFailure.QUOTA, "OpenRouter")))
        // Removed or renamed since: the chat's.
        assertEquals(UsageTarget("a"), target(failed(LlmFailure.QUOTA, "Gone")))
        listOf(LlmFailure.AUTH, LlmFailure.OVERLOADED, LlmFailure.CONTEXT_OVERFLOW, LlmFailure.OTHER).forEach { assertNull(target(failed(it))) }
        assertNull(target(RunState()))
        // A dismissed error's failure, still kept to spot a repeat, isn't a message.
        assertNull(target(RunState(failure = failure(LlmFailure.QUOTA))))
        val spent = RunNote.BudgetStopped(BudgetReached(BudgetLimit.TOKENS, tokens = 200_000, costUsd = 0.0, minutes = 0, paused = false))
        assertEquals(UsageTarget("a"), target(RunState(notice = spent.english, noticeNote = spent)))
    }

    @Test
    fun `slash usage opens the page at the chat's provider`() {
        show(Fx.state(Fx.conversation, provider = Fx.router))
        compose.onNode(hasSetTextAction()).performTextInput("/usa")
        compose.waitForIdle()
        compose.onNodeWithText("/usage", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(listOf(UsageTarget("r")), opened)
        // Acting commands clear the box.
        compose.onAllNodesWithText("/usa").assertCountEquals(0)
    }

    @Test
    fun `the limit reached banner opens the page`() {
        show(Fx.state(Fx.conversation, run = failed(LlmFailure.QUOTA)))
        tapUsage()
        assertEquals(listOf(UsageTarget("a")), opened)
    }

    @Test
    fun `so does the banner of a run a limit stopped with messages queued`() {
        show(Fx.state(Fx.conversation, run = failed(LlmFailure.QUOTA).copy(queued = listOf(QueuedMessage("q1", "And the docs", createdAt = Fx.T0)))))
        tapUsage()
        assertEquals(listOf(UsageTarget("a")), opened)
    }

    @Test
    fun `and the budget pause`() {
        show(Fx.state(Fx.conversation, run = RunState(running = true, budgetPause = BudgetPause(BudgetLimit.TOKENS, "Paused: reached the 200k-token budget for this task."))))
        tapUsage()
        assertEquals(listOf(UsageTarget("a")), opened)
    }

    @Test
    fun `another failure has no such link`() {
        show(Fx.state(Fx.conversation, run = failed(LlmFailure.AUTH)))
        compose.onAllNodesWithText("Usage & limits").assertCountEquals(0)
    }
}
