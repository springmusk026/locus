package dev.locus.feature.chat

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.ModelRef
import dev.locus.core.model.Project
import dev.locus.core.model.ProjectRemote
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.SshHost
import dev.locus.feature.chat.agents.AgentMachine
import dev.locus.feature.chat.agents.AgentRow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The model sheet's "Coding agents" card (docs/design/unified-agent-chats.md, "Picking an agent"): where
 * [buildModelPicker] puts it, what each row can do ([agentAccess]) and what a pick does next ([agentStep]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentPickerTest {
    private val anthropic = chatProvider(ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"))
    private val lists = mapOf("a" to ModelList.Loaded(listOf(RemoteModel("claude-opus-5-5"), RemoteModel("claude-haiku-5"))))
    private val inUse = ChatControls(model = "claude-opus-5-5")

    private fun spec(id: String) = AgentCatalog.find(id, emptyList())!!
    private val custom = ExternalAgentSpec.custom(CustomAgent("custom-1", "Goose", "goose acp"))
    private val mac = AgentMachine("h1", "mac-mini", "/Users/sam/garden")

    private val data = AgentPickerData(
        agents = listOf(
            AgentRow(spec("claude-acp"), AgentPhoneStatus.READY),
            AgentRow(spec("codex-acp"), AgentPhoneStatus.NEEDS_SIGN_IN),
            AgentRow(spec("opencode"), AgentPhoneStatus.NOT_INSTALLED),
            AgentRow(custom, AgentPhoneStatus.INSTALLED),
        ),
    )

    private fun build(recents: List<ModelRef> = emptyList(), query: String = "") =
        buildModelPicker(listOf(anthropic), lists, "a", inUse, emptyList(), recents, query)

    private fun AgentTab.ids() = (ready + more + unavailable).map { it.id }

    @Test
    fun `agents have their own tab with every agent, and the models keep theirs`() {
        // Before the tabs the agents were a card between Recent and the providers; now no model section holds them.
        assertEquals(listOf(RECENT_KEY, "a"), build(recents = listOf(ModelRef("a", "claude-haiku-5"))).map { it.key })
        assertEquals(listOf("claude-acp", "codex-acp", "opencode", "custom-1"), agentPickRows(data, "").map { it.id })
        assertEquals(setOf("claude-acp", "codex-acp", "opencode", "custom-1"), agentTab(data, "").ids().toSet())
    }

    @Test
    fun `the sheet opens on Models, and on Coding agents for slash acp or a picked agent`() {
        assertEquals(PickerTab.Models, initialPickerTab(data, agentsFirst = false))
        assertEquals(PickerTab.Agents, initialPickerTab(data, agentsFirst = true))
        assertEquals(PickerTab.Agents, initialPickerTab(data.copy(chosen = "codex-acp", home = true), agentsFirst = false))
        // Where agents aren't offered (Compare, Run with) there is no tab to open, `/acp` or not.
        assertEquals(PickerTab.Models, initialPickerTab(null, agentsFirst = true))
    }

    @Test
    fun `no agents data, no tab`() {
        assertFalse(agentsTabShown(null))
        assertFalse(agentsTabShown(AgentPickerData()))
        assertTrue(agentsTabShown(AgentPickerData(hasMachines = true)))
        assertTrue(agentsTabShown(data))
    }

    @Test
    fun `search matches agents by name or id, and leaves the tab empty when none match`() {
        assertEquals(listOf("codex-acp"), agentTab(data, "codex").ids())
        assertEquals(listOf("custom-1"), agentTab(data, "goose").ids())
        assertEquals(0, agentTab(data, "opus").count)
        // Models never match an agent's name.
        assertTrue(build(query = "codex").all { it.rows.isEmpty() })
    }

    @Test
    fun `with nowhere to run, the tab stays to offer setting up, but not while searching`() {
        val nowhere = data.copy(agents = data.agents.filterNot { it.spec.custom }.map { it.copy(status = AgentPhoneStatus.LINUX_MISSING) })
        assertTrue(nowhere.nowhere)
        assertTrue(agentsTabShown(nowhere))
        assertFalse(nowhere.copy(hasMachines = true).nowhere)
        assertFalse(data.nowhere)
        assertEquals(0, agentTab(nowhere.copy(agents = emptyList()), "x").count)
    }

    @Test
    fun `ready agents come first, missing ones fold under More agents, and ones that can't run here go last`() {
        val tab = agentTab(
            data.copy(
                agents = listOf(
                    AgentRow(spec("codex-acp"), AgentPhoneStatus.NEEDS_SIGN_IN),
                    AgentRow(spec("antigravity-acp"), AgentPhoneStatus.DESKTOP_ONLY),
                    AgentRow(spec("opencode"), AgentPhoneStatus.NOT_INSTALLED),
                    AgentRow(spec("kiro"), AgentPhoneStatus.CHECKING),
                    AgentRow(spec("claude-acp"), AgentPhoneStatus.READY),
                    AgentRow(spec("github-copilot-cli"), AgentPhoneStatus.INSTALLED),
                ),
            ),
            "",
        )
        assertEquals(listOf("claude-acp", "github-copilot-cli", "codex-acp", "kiro"), tab.ready.map { it.id })
        assertEquals(listOf("opencode"), tab.more.map { it.id })
        assertTrue(tab.more.single().installable)
        assertEquals(listOf("antigravity-acp"), tab.unavailable.map { it.id })
        assertEquals(AgentAccess.NEEDS_COMPUTER, tab.unavailable.single().access)
        // With the project linked to a computer, Antigravity runs there and joins the ready ones.
        val linked = agentTab(data.copy(agents = listOf(AgentRow(spec("antigravity-acp"), AgentPhoneStatus.DESKTOP_ONLY)), machine = mac), "")
        assertEquals(listOf("antigravity-acp"), linked.ready.map { it.id })
    }

    @Test
    fun `an agent that works without a sign-in comes right after the signed-in ones`() {
        val tab = agentTab(
            data.copy(
                agents = listOf(
                    AgentRow(spec("codex-acp"), AgentPhoneStatus.NEEDS_SIGN_IN),
                    AgentRow(spec("github-copilot-cli"), AgentPhoneStatus.INSTALLED),
                    AgentRow(spec("opencode"), AgentPhoneStatus.READY_NO_SIGN_IN),
                    AgentRow(spec("claude-acp"), AgentPhoneStatus.READY),
                ),
            ),
            "",
        )
        assertEquals(listOf("claude-acp", "opencode", "github-copilot-cli", "codex-acp"), tab.ready.map { it.id })
    }

    @Test
    fun `each row says where its agent can run`() {
        fun access(status: AgentPhoneStatus, machine: AgentMachine? = null, spec: ExternalAgentSpec = spec("codex-acp")) = agentAccess(AgentRow(spec, status), machine)

        assertEquals(AgentAccess.PHONE, access(AgentPhoneStatus.READY))
        assertEquals(AgentAccess.PHONE, access(AgentPhoneStatus.CHECKING))
        assertEquals(AgentAccess.PHONE, access(AgentPhoneStatus.NOT_INSTALLED))
        assertEquals(AgentAccess.BOTH, access(AgentPhoneStatus.INSTALLED, mac))
        assertEquals(AgentAccess.MACHINE, access(AgentPhoneStatus.LINUX_MISSING, mac))
        assertEquals(AgentAccess.NEEDS_LINUX, access(AgentPhoneStatus.LINUX_MISSING))
        assertEquals(AgentAccess.NEEDS_COMPUTER, access(AgentPhoneStatus.DESKTOP_ONLY))
        assertEquals(AgentAccess.MACHINE, access(AgentPhoneStatus.DESKTOP_ONLY, mac))
        assertFalse(AgentAccess.NEEDS_LINUX.usable)
        assertFalse(AgentAccess.NEEDS_COMPUTER.usable)
    }

    @Test
    fun `only a built-in agent that's missing on the phone offers Install`() {
        val rows = agentPickRows(data, "").associateBy { it.id }
        assertTrue(rows.getValue("opencode").installable)
        assertFalse(rows.getValue("claude-acp").installable)
        assertFalse(agentPickRows(data.copy(agents = listOf(AgentRow(custom, AgentPhoneStatus.NOT_INSTALLED))), "").single().installable)
        val linuxMissing = data.copy(agents = listOf(AgentRow(spec("opencode"), AgentPhoneStatus.LINUX_MISSING)), machine = mac)
        assertFalse(agentPickRows(linuxMissing, "").single().installable)
    }

    @Test
    fun `a withdrawn agent not on the phone doesn't count as running there`() {
        // Antigravity can't be installed on the phone any more (#780): SSH only, with Linux set up or not.
        val agyOnly = AgentPickerData(agents = listOf(AgentRow(spec("antigravity-acp"), AgentPhoneStatus.DESKTOP_ONLY), AgentRow(spec("claude-acp"), AgentPhoneStatus.LINUX_MISSING)))
        assertTrue(agyOnly.nowhere)
        assertFalse(agyOnly.copy(hasMachines = true).nowhere)
        // A copy already there runs on the phone.
        assertFalse(agyOnly.copy(agents = listOf(AgentRow(spec("antigravity-acp"), AgentPhoneStatus.READY))).nowhere)
    }

    @Test
    fun `a withdrawn agent runs on the phone only where a copy is, and never offers Install`() {
        val agy = spec("antigravity-acp")
        assertEquals(AgentAccess.NEEDS_COMPUTER, agentAccess(AgentRow(agy, AgentPhoneStatus.DESKTOP_ONLY), null))
        assertEquals(AgentAccess.MACHINE, agentAccess(AgentRow(agy, AgentPhoneStatus.DESKTOP_ONLY), mac))
        assertEquals(AgentAccess.PHONE, agentAccess(AgentRow(agy, AgentPhoneStatus.READY), null))
        assertEquals(AgentAccess.BOTH, agentAccess(AgentRow(agy, AgentPhoneStatus.NEEDS_SIGN_IN), mac))
        for (status in AgentPhoneStatus.entries) {
            assertFalse(agentPickRows(AgentPickerData(agents = listOf(AgentRow(agy, status))), "").single().installable, status.name)
            assertFalse(agentPickRows(AgentPickerData(agents = listOf(AgentRow(agy, status)), machine = mac), "").single().installable, status.name)
        }
        // Not on the phone and no computer: listed last, saying why, not under More agents.
        val tab = agentTab(AgentPickerData(agents = listOf(AgentRow(agy, AgentPhoneStatus.DESKTOP_ONLY))), "")
        assertEquals(listOf("antigravity-acp"), tab.unavailable.map { it.id })
        assertTrue(tab.more.isEmpty())
    }

    @Test
    fun `a pick explains first, asks where when both can run, else starts`() {
        val codex = AgentRow(spec("codex-acp"), AgentPhoneStatus.READY)

        assertEquals(AgentStep.Explain, agentStep(codex, data, explained = false))
        assertEquals(AgentStep.Start(null), agentStep(codex, data, explained = true))
        assertEquals(AgentStep.Where, agentStep(codex, data.copy(machine = mac), explained = true))
        assertEquals(AgentStep.Start("h1"), agentStep(codex.copy(status = AgentPhoneStatus.LINUX_MISSING), data.copy(machine = mac), explained = true))
        assertEquals(AgentStep.Unavailable, agentStep(codex.copy(status = AgentPhoneStatus.LINUX_MISSING), data, explained = false))
    }

    @Test
    fun `the card's data takes the project's linked machine and the explained flag from settings`() {
        val project = Project("p1", "garden", "projects/garden")
        val s = AppSettings(
            sshHosts = listOf(SshHost(id = "h1", alias = "mac-mini", host = "10.0.0.2", user = "sam")),
            projectRemotes = mapOf("p1" to ProjectRemote("h1", "/Users/sam/garden")),
            externalAgentsExplained = false,
        )
        val specs = listOf(spec("claude-acp"), spec("codex-acp"))

        val built = agentPickerData(specs, mapOf("claude-acp" to AgentPhoneStatus.READY), s, project, install = null)

        assertEquals(mac.copy(folder = "/Users/sam/garden"), built.machine)
        assertTrue(built.hasMachines)
        assertFalse(built.explained)
        assertEquals(listOf(AgentPhoneStatus.READY, AgentPhoneStatus.CHECKING), built.agents.map { it.status })
        assertNull(agentPickerData(specs, emptyMap(), s, project = null, install = null).machine)
    }
}
