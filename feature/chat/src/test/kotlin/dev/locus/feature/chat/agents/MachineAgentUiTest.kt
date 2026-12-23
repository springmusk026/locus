package dev.locus.feature.chat.agents

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.LoginPrompt
import dev.locus.core.data.acp.MachineAgentState
import dev.locus.core.designsystem.LocusTheme
import dev.locus.feature.chat.AgentPickActions
import dev.locus.feature.chat.AgentPickerData
import dev.locus.feature.chat.AgentsTab
import dev.locus.feature.chat.R
import dev.locus.feature.chat.agentTab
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

/** Choosing where an agent runs, and its state and set-up on a machine (docs/design/external-agents.md, "Where an agent runs"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h1400dp")
class MachineAgentUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val codex = AgentCatalog.find("codex-acp", emptyList())!!
    private val mac = AgentMachine("h1", "mac-mini")

    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun machine(status: MachineAgentState.Status?, denied: Boolean = false, actions: MachineAgentActions = MachineAgentActions()) {
        show { MachineAgentSheet(codex, mac, status?.let { MachineAgentState(it) }, denied, actions, onDismiss = {}) }
    }

    @Test
    fun `not installed shows the exact command, and nothing runs until Install is pressed`() {
        var installs = 0
        machine(MachineAgentState.Status.NOT_INSTALLED, actions = MachineAgentActions(onInstall = { installs++ }))
        compose.onNodeWithText(codex.desktopInstall).assertIsDisplayed()
        assertEquals(0, installs)
        compose.onNodeWithText(text(R.string.agents_start_chat)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.agents_machine_install, "mac-mini")).performClick()
        assertEquals(1, installs)
    }

    @Test
    fun `with commands denied nothing is looked up and no button runs anything`() {
        var checks = 0
        machine(null, denied = true, actions = MachineAgentActions(onCheck = { checks++ }))
        compose.waitForIdle()
        assertEquals(0, checks)
        compose.onNodeWithText(text(R.string.agents_machine_denied_body)).assertIsDisplayed()
        compose.onNodeWithText(codex.desktopInstall).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.agents_machine_install, "mac-mini")).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.agents_machine_check_again)).assertDoesNotExist()
    }

    @Test
    fun `opening the machine's sheet looks once`() {
        val checks = mutableListOf<Boolean>()
        machine(MachineAgentState.Status.READY, actions = MachineAgentActions(onCheck = { checks += it }))
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.agents_machine_check_again)).performClick()
        assertEquals(listOf(false, true), checks)
    }

    @Test
    fun `the last place starts with one tap, and another machine needs its folder first`() {
        val where = AgentWhere(listOf(mac, AgentMachine("h2", "nas"), AgentMachine("h3", "new-box", confirmed = false)), recents = mapOf("h1" to listOf("/Users/sam/app")))
        val started = mutableListOf<PlaceChoice>()
        show { PlaceSheet(AgentRow(codex, AgentPhoneStatus.READY), placeOptions(where, null), where, null, AgentPlace("h1", "/Users/sam/app"), "Start", onDismiss = {}, onInstall = {}) { started += it } }
        compose.onNodeWithText("Start").performClick()
        assertEquals(listOf(PlaceChoice("h1", null, "/Users/sam/app")), started)
        compose.onNodeWithText("nas").performClick()
        compose.onNodeWithText("Start").assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.agents_place_pick_folder, "nas", "Codex")).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("new-box").assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.agents_where_this_phone)).performClick()
        compose.onNodeWithText("Start").assertIsEnabled().performClick()
        assertEquals(PlaceChoice(null, null, null), started.last())
    }

    @Test
    fun `the place on an agent's row changes it, and the row still picks the agent`() {
        val where = AgentWhere(listOf(mac), last = mapOf("codex-acp" to AgentPlace("h1", "/Users/sam/app")))
        val data = AgentPickerData(agents = listOf(AgentRow(codex, AgentPhoneStatus.READY)), where = where)
        val taps = mutableListOf<String>()
        show {
            Column {
                AgentsTab(agentTab(data, ""), data, temporary = false, searching = false, onPick = { taps += "pick" }, onInstall = {}, onPlace = { taps += "place" }, AgentPickActions())
            }
        }
        val place = text(R.string.agents_where_on_machine, "mac-mini") + " · /Users/sam/app. " + text(R.string.agents_place_change, "Codex")
        compose.onNodeWithContentDescription(place).assertIsDisplayed().performClick()
        compose.onNodeWithText("Codex").performClick()
        assertEquals(listOf("place", "pick"), taps)
    }

    private fun banner(header: ExternalChatHeader, problem: ExternalProblem) {
        show { PhaseBanner(header, ExternalChatState(phase = ExternalPhase.Offline(problem)), ExternalChatActions()) }
    }

    private val chat = ExternalChatHeader("Build", codex, ExternalWhere.Ssh("h1", "mac-mini", "/Users/sam/app"))

    @Test
    fun `a chat whose agent isn't on the machine offers to install it there`() {
        banner(chat, ExternalProblem.NotInstalled(null))
        compose.onNodeWithText(codex.desktopInstall).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.agents_machine_install, "mac-mini")).assertIsDisplayed()
    }

    @Test
    fun `Cancel in the chat's install sheet stops the install, on the phone and on a machine`() {
        for (header in listOf(chat, chat.copy(where = ExternalWhere.Phone("app")))) {
            var cancelled = 0
            show { ChatSheets(header, ExternalChatState(), AgentInstall("codex-acp", 1, 1, ""), null, ExternalChatActions(onCancelInstall = { cancelled++ }), signInOpen = false, outputOpen = false, {}, {}) }
            compose.onNodeWithText(text(R.string.agents_cancel)).performClick()
            assertEquals(1, cancelled)
            scenario?.close()
        }
    }

    @Test
    fun `with commands denied the chat shows the command alone`() {
        banner(chat.copy(machineCommands = false), ExternalProblem.NotInstalled(null))
        compose.onNodeWithText(codex.desktopInstall).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.agents_machine_install, "mac-mini")).assertDoesNotExist()
    }

    @Test
    fun `a chat on a machine starts no sign-in there until Sign in is tapped`() {
        var starts = 0
        val actions = ExternalChatActions(signIn = SignInActions(onStart = { starts++ }))
        val state = ExternalChatState(phase = ExternalPhase.SignIn(emptyList(), null))
        show { ExternalChatScreen(chat, true, state, emptyMap(), null, actions) }
        assertEquals(0, starts)
        compose.onNodeWithText(text(R.string.agents_sign_in)).performClick()
        compose.waitForIdle()
        assertEquals(1, starts)
    }

    @Test
    fun `a sign-in that ends on the machine's own localhost shows the command, not a page to open`() {
        val waiting = AgentSignIn("codex-acp", AgentSignIn.Phase.Waiting, LoginPrompt("https://auth.openai.com/oauth/authorize?redirect_uri=http%3A%2F%2Flocalhost%3A1455"), hostId = "h1")
        show { SignInSheet(codex, waiting, SignInActions(), machine = "mac-mini") }
        compose.onNodeWithText(codex.desktopSignIn!!).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.signin_open, "auth.openai.com")).assertDoesNotExist()
    }

    @Test
    fun `a chat on a removed machine says so and offers no reconnect`() {
        banner(chat.copy(where = ExternalWhere.Ssh("h1", "", "/Users/sam/app")), ExternalProblem.SshFailed("No such machine.", refused = true))
        compose.onNodeWithText(text(R.string.external_problem_removed_title)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.external_reconnect)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.agents_machine_open_ssh)).assertDoesNotExist()
    }

    @Test
    fun `a missing program is named from the installer's own words`() {
        assertEquals("npm", missingTool("zsh:1: command not found: npm"))
        assertEquals("npm", missingTool("sh: 1: npm: not found"))
        assertEquals("curl", missingTool("bash: line 1: curl: command not found"))
        assertEquals("unzip", missingTool("error: unzip is required to install"))
        assertNull(missingTool("npm error 404 Not Found"))
        assertNull(missingTool("curl: (6) Could not resolve host: opencode.ai"))
    }
}
