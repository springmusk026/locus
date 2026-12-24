package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.LocusTheme
import dev.locus.feature.chat.R
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Antigravity on an x86_64 device, which Google has no build for: not on the phone, it's offered only on a computer and
 * says why, with no Install anywhere; a copy already on the phone shows as any installed agent. On ARM it installs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class AgentWithdrawnUiTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val agy = AgentCatalog.builtInFor(x86 = true).first { it.id == "antigravity-acp" }
    private val reason: String get() = context.getString(R.string.agents_phone_withdrawn, agy.name)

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
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    private fun state(status: AgentPhoneStatus, machines: Map<String, AgentMachine> = emptyMap()) =
        AgentsUiState(agents = listOf(AgentRow(agy, status)), machines = machines, where = machines.mapValues { (_, m) -> AgentWhere(listOf(m)) }, loaded = true)

    @Test
    fun `not on the phone, its row says it runs on a computer`() {
        show { AgentsScreen(state(AgentPhoneStatus.DESKTOP_ONLY), null, null, AgentsActions()) }
        compose.onNodeWithText(context.getString(R.string.agents_where_computer_only)).assertExists()
        compose.onNodeWithText(context.getString(R.string.agents_where_phone_or_computer)).assertDoesNotExist()
    }

    @Test
    fun `a copy on the phone, its row says phone or computer`() {
        show { AgentsScreen(state(AgentPhoneStatus.READY), null, null, AgentsActions()) }
        compose.onNodeWithText(context.getString(R.string.agents_where_phone_or_computer)).assertExists()
    }

    @Test
    fun `not on the phone, its sheet says why and offers no install`() {
        show { AgentsScreen(state(AgentPhoneStatus.DESKTOP_ONLY), null, null, AgentsActions(), initialSheet = "details:antigravity-acp") }
        compose.onNodeWithText(reason).assertExists()
        compose.onNodeWithText(context.getString(R.string.agents_cant_start_yet)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.agents_install)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.agents_install_steps)).assertDoesNotExist()
    }

    @Test
    fun `while it's checked, its sheet says so, not install steps`() {
        show { AgentsScreen(state(AgentPhoneStatus.CHECKING), null, null, AgentsActions(), initialSheet = "details:antigravity-acp") }
        compose.onNodeWithText(context.getString(R.string.agents_install_steps)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.agents_install)).assertDoesNotExist()
        compose.onNodeWithText(reason).assertDoesNotExist()
        // The list row's chip, the sheet's subtitle and its phone section.
        compose.onAllNodesWithText(context.getString(R.string.agents_status_checking)).assertCountEquals(3)
    }

    @Test
    fun `a copy on the phone, its sheet is as for any installed agent`() {
        show { AgentsScreen(state(AgentPhoneStatus.READY), null, null, AgentsActions(), initialSheet = "details:antigravity-acp") }
        compose.onNodeWithText(context.getString(R.string.agents_installed_body)).assertExists()
        compose.onNodeWithText(reason).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.agents_install)).assertDoesNotExist()
    }

    @Test
    fun `starting it, the phone choice says there's no build, not that it isn't installed`() {
        val mac = AgentMachine("h1", "mac-mini", "/Users/sam/garden")
        show { AgentsScreen(state(AgentPhoneStatus.DESKTOP_ONLY, mapOf("p1" to mac)), null, "p1", AgentsActions(), initialSheet = "start:antigravity-acp") }
        compose.onNodeWithText(context.getString(R.string.agents_start_no_phone_build)).assertExists()
        compose.onNodeWithText(context.getString(R.string.agents_status_not_installed)).assertDoesNotExist()
    }

    @Test
    fun `while it's checked, neither the row nor the start sheet says it can't run on the phone`() {
        show { AgentsScreen(state(AgentPhoneStatus.CHECKING, mapOf("p1" to AgentMachine("h1", "mac-mini", "/Users/sam/garden"))), null, "p1", AgentsActions(), initialSheet = "start:antigravity-acp") }
        compose.onNodeWithText(context.getString(R.string.agents_where_phone_or_computer)).assertExists()
        compose.onNodeWithText(context.getString(R.string.agents_start_no_phone_build)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.agents_status_not_installed)).assertDoesNotExist()
    }

    @Test
    fun `an old phone chat whose program is gone gives the reason, Reconnect, and no Install`() {
        val header = ExternalChatHeader("Backup validation", agy, ExternalWhere.Phone("dayledger"))
        val state = ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.NotInstalled(null)))
        show { PhaseBanner(header, state, ExternalChatActions()) }
        compose.onNodeWithText(context.getString(R.string.external_problem_withdrawn_phone, agy.name)).assertExists()
        compose.onNodeWithText(context.getString(R.string.external_problem_missing_phone, agy.name)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.agents_install)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.external_reconnect)).assertExists()
    }

    @Test
    fun `on ARM its sheet lists the install steps and Install`() {
        val arm = AgentCatalog.builtInFor(x86 = false).first { it.id == "antigravity-acp" }
        val state = AgentsUiState(agents = listOf(AgentRow(arm, AgentPhoneStatus.NOT_INSTALLED)), loaded = true)
        show { AgentsScreen(state, null, null, AgentsActions(), initialSheet = "details:antigravity-acp") }
        compose.onNodeWithText(context.getString(R.string.agents_install)).assertExists()
        compose.onNodeWithText(context.getString(R.string.agents_step_download)).assertExists()
        compose.onNodeWithText(reason).assertDoesNotExist()
    }

    @Test
    fun `an install whose version its maker removed says so, another failure says a step failed`() {
        val gone = context.getString(R.string.agents_install_gone, agy.name)
        val general = context.getString(R.string.agents_install_failed_body)
        val failed = AgentInstall("antigravity-acp", 2, 2, "", AgentInstall.Result.FAILED, exitCode = ExternalAgentSpec.GONE_EXIT)
        show { AgentsScreen(state(AgentPhoneStatus.NOT_INSTALLED), failed, null, AgentsActions()) }
        compose.onNodeWithText(gone).assertExists()
        compose.onNodeWithText(general).assertDoesNotExist()
        scenario?.close()
        show { AgentsScreen(state(AgentPhoneStatus.NOT_INSTALLED), failed.copy(exitCode = 1), null, AgentsActions()) }
        compose.onNodeWithText(general).assertExists()
        compose.onNodeWithText(gone).assertDoesNotExist()
    }

    @Test
    fun `another agent's old phone chat still offers Install`() {
        val header = ExternalChatHeader("Port the routes", AgentCatalog.builtIn.first { it.id == "opencode" }, ExternalWhere.Phone("garden"))
        val state = ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.NotInstalled(null)))
        show { PhaseBanner(header, state, ExternalChatActions()) }
        compose.onNodeWithText(context.getString(R.string.agents_install)).assertExists()
    }
}
