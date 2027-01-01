package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AcpAgentInfo
import dev.locus.core.data.acp.AgentBrief
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.MachineAgentState
import dev.locus.core.designsystem.LocusTheme
import dev.locus.feature.chat.R
import java.time.LocalDate
import kotlin.test.assertEquals
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** An agent too old for what its vendor changes (#979), and what an agent is told about where it runs (#980). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class AgentVersionUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val phone = ExternalChatHeader("Build", claude, ExternalWhere.Phone("projects/app"))
    private val mac = phone.copy(where = ExternalWhere.Ssh("h1", "mac-mini", "/Users/sam/app"))
    private val before = LocalDate.of(2027, 2, 15)
    private val update by lazy { context.getString(R.string.external_modes_update) }
    private val updateOnMac by lazy { context.getString(R.string.agents_old_update_on, "mac-mini") }

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { Column(Modifier.verticalScroll(rememberScrollState())) { content() } } }
        }
        compose.waitForIdle()
    }

    private fun ready(version: String?, takesText: Boolean = false) = ExternalChatState(
        phase = ExternalPhase.Ready,
        agent = AcpAgentInfo(1, "claude", null, version, loadSession = true, promptImage = false, authMethods = emptyList(), systemPrompt = takesText),
    )

    @Test
    fun `the words change on the day itself`() {
        val oldest = claude.oldest!!
        show {
            OldVersionBanner(claude, "0.117.1", oldest, today = before)
            OldVersionLine(oldest, today = before)
        }
        compose.onNodeWithText("Update Claude before February 16, 2027").assertExists()
        compose.onNodeWithText("Update before Feb 16, 2027").assertExists()
        // The vendor only says it may.
        compose.onNodeWithText("its auto mode may stop working then", substring = true).assertExists()
        scenario?.close()
        show {
            OldVersionBanner(claude, "0.117.1", oldest, today = before.plusDays(1))
            OldVersionLine(oldest, today = before.plusDays(1))
        }
        compose.onNodeWithText("Claude is too old for auto mode").assertExists()
        compose.onNodeWithText("Update needed").assertExists()
        compose.onNodeWithText("its auto mode may no longer work", substring = true).assertExists()
    }

    @Test
    fun `a chat with a too old agent offers the update, runs it only on a tap, and can be closed`() {
        var installs = 0
        show { PhaseBanner(phone, ready("0.117.1"), ExternalChatActions(onInstall = { installs++ })) }
        assertEquals(0, installs)
        compose.onNodeWithText(update).performClick()
        assertEquals(1, installs)
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.onNodeWithText(update).assertDoesNotExist()
    }

    @Test
    fun `a new enough, unknown or unreadable version says nothing`() {
        show { listOf("0.118.0", null, "nightly").forEach { PhaseBanner(phone, ready(it), ExternalChatActions()) } }
        compose.onNodeWithText(update).assertDoesNotExist()
    }

    @Test
    fun `on a computer the command is shown with the button, and alone where commands are denied`() {
        var installs = 0
        show { PhaseBanner(mac, ready("0.117.1"), ExternalChatActions(onInstall = { installs++ })) }
        compose.onNodeWithText(claude.desktopInstall).assertExists()
        compose.onNodeWithText(updateOnMac).performClick()
        assertEquals(1, installs)
        scenario?.close()
        show { PhaseBanner(mac.copy(machineCommands = false), ready("0.117.1"), ExternalChatActions()) }
        compose.onNodeWithText(claude.desktopInstall).assertExists()
        compose.onNodeWithText(updateOnMac).assertDoesNotExist()
    }

    private fun where(version: String?) = AgentWhere(
        machines = listOf(AgentMachine("h1", "mac-mini")),
        states = mapOf(MachineAgent("claude-acp", "h1") to MachineAgentState(MachineAgentState.Status.READY, version = version)),
    )

    @Test
    fun `the row says where the old one is`() {
        show { OldVersionsOf(AgentRow(claude, AgentPhoneStatus.READY, version = "0.118.1"), where("0.117.1")) }
        compose.onNodeWithText("mac-mini", substring = true).assertExists()
        compose.onNodeWithText(context.getString(R.string.agents_where_this_phone), substring = true).assertDoesNotExist()
        scenario?.close()
        show { OldVersionsOf(AgentRow(claude, AgentPhoneStatus.READY, version = "0.117.1"), where("0.117.1")) }
        compose.onNodeWithText(context.getString(R.string.agents_where_this_phone) + ", mac-mini", substring = true).assertExists()
        scenario?.close()
        // A copy that's gone from the phone says nothing any more.
        show { OldVersionsOf(AgentRow(claude, AgentPhoneStatus.NOT_INSTALLED, version = "0.117.1"), where(null)) }
        compose.onNodeWithText("Update", substring = true).assertDoesNotExist()
    }

    @Test
    fun `the machine's sheet updates with the command it shows`() {
        var installs = 0
        val state = MachineAgentState(MachineAgentState.Status.READY, version = "0.117.1")
        show { MachineBody(claude, "mac-mini", state, MachineAgentActions(onInstall = { installs++ })) }
        compose.onNodeWithText(claude.desktopInstall).assertExists()
        compose.onNodeWithText(updateOnMac).performClick()
        assertEquals(1, installs)
    }

    private fun brief(brief: AgentBrief?, refused: Boolean = false, actions: BriefActions = BriefActions()) = show { AgentBriefSheet("Claude", brief, refused, actions) {} }

    @Test
    fun `the sheet shows the exact text and leaves the project's instructions to the user`() {
        val asked = mutableListOf<Boolean>()
        brief(AgentBrief("You run here.", "Garden", AgentBrief.Instructions.OFF), actions = BriefActions(onInstructions = { asked += it }))
        compose.onNodeWithText("You run here.").assertExists()
        compose.onNode(isToggleable()).assertIsOff().performClick()
        assertEquals(listOf(true), asked)
    }

    @Test
    fun `instructions that couldn't be checked, and a refused text, say so`() {
        brief(AgentBrief("You run here.", "Garden", AgentBrief.Instructions.UNCHECKED), refused = true)
        compose.onNode(isToggleable()).assertIsOn()
        compose.onNodeWithText(context.getString(R.string.external_brief_unchecked)).assertExists()
        compose.onNodeWithText(context.getString(R.string.external_brief_refused, "Claude")).assertExists()
    }

    @Test
    fun `without instructions there's no switch`() {
        brief(AgentBrief("You run here.", "Garden"))
        compose.onNode(isToggleable()).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.external_brief_no_instructions, "Garden")).assertExists()
    }

    @Test
    fun `the chat's menu has it only for an agent that takes such a text`() {
        val label = context.getString(R.string.external_brief_title, "Claude")
        for ((takes, shown) in listOf(true to 1, false to 0)) {
            var reads = 0
            scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
                it.setContent {
                    LocusTheme(darkTheme = false) {
                        ExternalChatScreen(phone, true, ready("0.118.1", takes), emptyMap(), null, ExternalChatActions(brief = BriefActions(onShow = { reads++ })), brief = AgentBrief("You run here."))
                    }
                }
            }
            compose.waitForIdle()
            // The first is the top bar's; the message box's + has the same name.
            compose.onAllNodesWithContentDescription(context.getString(R.string.external_more)).onFirst().performClick()
            if (takes) {
                compose.onNodeWithText(label).performScrollTo().performClick()
                compose.onNodeWithText("You run here.").performScrollTo()
            } else {
                compose.onNodeWithText(label).assertDoesNotExist()
            }
            assertEquals(shown, reads)
            scenario?.close()
        }
    }
}
