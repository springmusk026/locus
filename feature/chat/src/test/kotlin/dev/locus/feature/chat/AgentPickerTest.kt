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

    private fun build(agents: AgentPickerData?, query: String = "", recents: List<ModelRef> = emptyList(), agentsFirst: Boolean = false) =
        buildModelPicker(listOf(anthropic), lists, "a", inUse, emptyList(), recents, query, agents = agents, agentsFirst = agentsFirst)

    @Test
    fun `the card comes after recents and before the providers, with every agent`() {
        val sections = build(data, recents = listOf(ModelRef("a", "claude-haiku-5")))

        assertEquals(listOf(RECENT_KEY, AGENTS_KEY, "a"), sections.map { it.key })
        assertEquals(listOf("claude-acp", "codex-acp", "opencode", "custom-1"), sections[1].agents.map { it.id })
    }

    @Test
    fun `without recents the card comes first, and slash acp puts it first anyway`() {
        assertEquals(listOf(AGENTS_KEY, "a"), build(data).map { it.key })
        assertEquals(listOf(AGENTS_KEY, RECENT_KEY, "a"), build(data, recents = listOf(ModelRef("a", "claude-haiku-5")), agentsFirst = true).map { it.key })
    }

    @Test
    fun `no agents data, no card`() {
        assertTrue(build(null).none { it.key == AGENTS_KEY })
    }

    @Test
    fun `search matches agents by name or id, and drops the card when none match`() {
        assertEquals(listOf("codex-acp"), build(data, query = "codex").single { it.key == AGENTS_KEY }.agents.map { it.id })
        assertEquals(listOf("custom-1"), build(data, query = "goose").single { it.key == AGENTS_KEY }.agents.map { it.id })
        assertTrue(build(data, query = "opus").none { it.key == AGENTS_KEY })
    }

    @Test
    fun `with nowhere to run, the card stays to offer setting up, but not while searching`() {
        val nowhere = data.copy(agents = data.agents.filterNot { it.spec.custom }.map { it.copy(status = AgentPhoneStatus.LINUX_MISSING) })
        assertTrue(nowhere.nowhere)
        assertTrue(build(nowhere).any { it.key == AGENTS_KEY })
        assertFalse(nowhere.copy(hasMachines = true).nowhere)
        assertFalse(data.nowhere)
        assertTrue(build(nowhere.copy(agents = emptyList()), query = "x").none { it.key == AGENTS_KEY })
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
