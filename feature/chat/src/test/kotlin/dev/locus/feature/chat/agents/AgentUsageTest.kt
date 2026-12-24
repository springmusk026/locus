package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AcpCommand
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalFailure
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.LocusTheme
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A coding agent's chat's ways to Usage & limits (docs/design/usage-limits.md, "Ways in"): `/usage`, the usage sheet and a limit's error. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h900dp-mdpi")
class AgentUsageTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val opened = mutableListOf<UsageTarget>()
    private val drafts = mutableListOf<String>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private val openCode = ExternalChatHeader("Dark mode", AgentCatalog.builtIn.first { it.id == "opencode" }, ExternalWhere.Phone("projects/app"))

    private fun show(state: ExternalChatState, header: ExternalChatHeader = openCode, usageSheet: Boolean = false) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    ProvideUsageLinks(UsageLinks({ t -> opened += t }, flowOf(null), { flowOf(null) }, { _, _, _ -> "" })) {
                        ExternalChatScreen(header, true, state, emptyMap(), null, ExternalChatActions(onDraftChange = { d -> drafts += d }), initialUsage = usageSheet)
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun type(text: String) {
        compose.onNode(hasSetTextAction()).performTextInput(text)
        compose.waitForIdle()
    }

    @Test
    fun `slash usage opens the page at the agent and clears the box`() {
        show(ExternalChatState(phase = ExternalPhase.Ready))
        type("/lim")
        compose.onNodeWithText("/usage", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(listOf(UsageTarget(agentId = "opencode")), opened)
        assertEquals("", drafts.last())
    }

    @Test
    fun `on a computer the page is told which one`() {
        show(ExternalChatState(phase = ExternalPhase.Ready), openCode.copy(where = ExternalWhere.Ssh("h1", "mac-mini", "/Users/sam/app")))
        type("/usage")
        compose.onNodeWithText("What's left: spend, balances and plan limits", useUnmergedTree = true).performClick()
        assertEquals(listOf(UsageTarget(agentId = "opencode", host = "mac-mini")), opened)
    }

    @Test
    fun `an agent's own usage command stays its own, with Locus's under limits`() {
        show(ExternalChatState(phase = ExternalPhase.Ready, commands = listOf(AcpCommand("/usage", "Show plan usage"))))
        type("/us")
        compose.onNodeWithText("Show plan usage", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("/limits", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Show plan usage", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        // The agent's goes in the box, to be sent to it.
        assertEquals("/usage ", drafts.last())
        assertEquals(emptyList(), opened)
    }

    @Test
    fun `an agent with both words keeps both`() {
        assertEquals(listOf("usage", "limits"), freeUsageWords(emptyList()))
        assertEquals(listOf("usage"), freeUsageWords(listOf(AcpCommand("limits"))))
        show(ExternalChatState(phase = ExternalPhase.Ready, commands = listOf(AcpCommand("usage"), AcpCommand("LIMITS"))))
        type("/")
        compose.onAllNodesWithText("What's left: spend, balances and plan limits", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `while the agent starts its commands aren't known`() {
        val starting = ExternalChatState(phase = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.STARTING))
        assertFalse(starting.commandsKnown)
        assertTrue(starting.copy(commands = listOf(AcpCommand("review"))).commandsKnown)
        assertTrue(ExternalChatState(phase = ExternalPhase.Ready).commandsKnown)
    }

    private val freeLimit = "Internal error: Free usage limit reached. Connect a provider or subscribe to OpenCode Go to keep going, or switch models."

    @Test
    fun `a limit's error links to the page next to Retry, another error doesn't`() {
        show(ExternalChatState(phase = ExternalPhase.Ready, failed = ExternalFailure(freeLimit, "hi", limit = true)))
        compose.onNodeWithText("Retry").assertExists()
        compose.onNodeWithText("Usage & limits").performClick()
        assertEquals(listOf(UsageTarget(agentId = "opencode")), opened)
        scenario?.close()
        show(ExternalChatState(phase = ExternalPhase.Ready, failed = ExternalFailure("Internal error: Overloaded", "hi")))
        compose.onNodeWithText("Retry").assertExists()
        compose.onAllNodesWithText("Usage & limits").assertCountEquals(0)
    }

    @Test
    fun `the usage sheet's link closes it and opens the page`() {
        show(ExternalChatState(phase = ExternalPhase.Ready), usageSheet = true)
        compose.onNodeWithContentDescription("Usage & limits").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf(UsageTarget(agentId = "opencode")), opened)
        compose.onNodeWithContentDescription("Usage & limits").assertDoesNotExist()
    }
}
