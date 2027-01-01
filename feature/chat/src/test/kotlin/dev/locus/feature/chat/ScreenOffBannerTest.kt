package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.agent.RunNote
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.agent.WakeStop
import dev.locus.core.data.agent.withNotice
import dev.locus.core.designsystem.LocusTheme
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The chat's notice about screen-off time (docs/design/stay-awake.md): Keep going, and closing it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h900dp-mdpi")
class ScreenOffBannerTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val done = mutableListOf<String>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(why: WakeStop, run: RunState = RunState(running = true)) = render {
        ChatScreen(
            state = Fx.state(Fx.conversation, run = run.withNotice(RunNote.WakeBudgetSpent(why))),
            onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onResume = {},
            onDismissMessages = { done += "closed" }, heatActions = HeatActions(keepGoing = { done += "going" }),
        )
    }

    private fun showAgent(phase: ExternalPhase) = render {
        ExternalChatScreen(
            ExternalChatHeader("Fix the build", AgentCatalog.builtIn.first(), ExternalWhere.Phone("projects/app")), true,
            ExternalChatState(phase = phase), emptyMap(), null, ExternalChatActions(),
            chrome = ExternalChrome(screenOff = ScreenOffState(WakeStop.LIMIT, { done += "going" }, { done += "closed" })),
        )
    }

    private fun render(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
        compose.waitForIdle()
    }

    private fun tapBoth() {
        compose.onNodeWithText("Keep going").performClick()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        assertEquals(listOf("going", "closed"), done)
    }

    @Test
    fun `Keep going and Dismiss do what they say`() {
        show(WakeStop.LIMIT)
        tapBoth()
    }

    @Test
    fun `it shows while only background helpers work`() {
        show(WakeStop.LIMIT, RunState(running = false, helpers = 1))
        tapBoth()
    }

    @Test
    fun `a coding agent's chat has the same one while its agent works`() {
        showAgent(ExternalPhase.Working(System.currentTimeMillis()))
        tapBoth()
    }

    @Test
    fun `a coding agent's chat with nothing running says nothing`() {
        showAgent(ExternalPhase.Ready)
        compose.onAllNodesWithText("Keep going").assertCountEquals(0)
    }

    @Test
    fun `where nothing more can be allowed there is no Keep going`() {
        show(WakeStop.PHONE)
        compose.onNodeWithText("Screen-off time used up").assertExists()
        compose.onAllNodesWithText("Keep going").assertCountEquals(0)
    }
}
