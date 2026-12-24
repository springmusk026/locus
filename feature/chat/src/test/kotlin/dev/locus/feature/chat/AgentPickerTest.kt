package dev.locus.feature.chat

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.ExternalChatInfo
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
import dev.locus.feature.chat.agents.AgentWhere
import dev.locus.feature.chat.agents.PlaceChoice
import dev.locus.feature.chat.agents.agentWhere
import dev.locus.feature.chat.agents.firstChoice
import dev.locus.feature.chat.agents.placeOptions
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
    private val agyX86 = AgentCatalog.builtInFor(x86 = true).first { it.id == "antigravity-acp" }
    private val custom = ExternalAgentSpec.custom(CustomAgent("custom-1", "Goose", "goose acp"))
    private val mac = AgentMachine("h1", "mac-mini", "/Users/sam/garden")
    private val unlinked = AgentWhere(listOf(mac.copy(folder = null)))
    private val linked = AgentWhere(listOf(mac))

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
        assertTrue(agentsTabShown(AgentPickerData(where = unlinked)))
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
        assertFalse(nowhere.copy(where = unlinked).nowhere)
        assertFalse(data.nowhere)
        assertEquals(0, agentTab(nowhere.copy(agents = emptyList()), "x").count)
    }

    @Test
    fun `ready agents come first, missing ones fold under More agents, and ones that can't run here go last`() {
        val tab = agentTab(
            data.copy(
                agents = listOf(
                    AgentRow(spec("codex-acp"), AgentPhoneStatus.NEEDS_SIGN_IN),
                    AgentRow(agyX86, AgentPhoneStatus.DESKTOP_ONLY),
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
        val there = agentTab(data.copy(agents = listOf(AgentRow(agyX86, AgentPhoneStatus.DESKTOP_ONLY)), where = linked), "")
        assertEquals(listOf("antigravity-acp"), there.ready.map { it.id })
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
        fun access(status: AgentPhoneStatus, machines: Boolean = false) = agentAccess(AgentRow(spec("codex-acp"), status), machines)

        assertEquals(AgentAccess.PHONE, access(AgentPhoneStatus.READY))
        assertEquals(AgentAccess.PHONE, access(AgentPhoneStatus.CHECKING))
        assertEquals(AgentAccess.PHONE, access(AgentPhoneStatus.NOT_INSTALLED))
        assertEquals(AgentAccess.BOTH, access(AgentPhoneStatus.INSTALLED, true))
        assertEquals(AgentAccess.MACHINE, access(AgentPhoneStatus.LINUX_MISSING, true))
        assertEquals(AgentAccess.NEEDS_LINUX, access(AgentPhoneStatus.LINUX_MISSING))
        assertEquals(AgentAccess.NEEDS_COMPUTER, access(AgentPhoneStatus.DESKTOP_ONLY))
        assertEquals(AgentAccess.MACHINE, access(AgentPhoneStatus.DESKTOP_ONLY, true))
        assertFalse(AgentAccess.NEEDS_LINUX.usable)
        assertFalse(AgentAccess.NEEDS_COMPUTER.usable)
    }

    @Test
    fun `only a built-in agent that's missing on the phone offers Install`() {
        val rows = agentPickRows(data, "").associateBy { it.id }
        assertTrue(rows.getValue("opencode").installable)
        assertFalse(rows.getValue("claude-acp").installable)
        assertFalse(agentPickRows(data.copy(agents = listOf(AgentRow(custom, AgentPhoneStatus.NOT_INSTALLED))), "").single().installable)
        val linuxMissing = data.copy(agents = listOf(AgentRow(spec("opencode"), AgentPhoneStatus.LINUX_MISSING)), where = linked)
        assertFalse(agentPickRows(linuxMissing, "").single().installable)
    }

    @Test
    fun `a withdrawn agent not on the phone doesn't count as running there`() {
        // Antigravity can't be installed on an x86 device: SSH only, with Linux set up or not.
        val agyOnly = AgentPickerData(agents = listOf(AgentRow(agyX86, AgentPhoneStatus.DESKTOP_ONLY), AgentRow(spec("claude-acp"), AgentPhoneStatus.LINUX_MISSING)))
        assertTrue(agyOnly.nowhere)
        assertFalse(agyOnly.copy(where = unlinked).nowhere)
        // A copy already there runs on the phone.
        assertFalse(agyOnly.copy(agents = listOf(AgentRow(agyX86, AgentPhoneStatus.READY))).nowhere)
    }

    @Test
    fun `a withdrawn agent runs on the phone only where a copy is, and never offers Install`() {
        val agy = agyX86
        assertEquals(AgentAccess.NEEDS_COMPUTER, agentAccess(AgentRow(agy, AgentPhoneStatus.DESKTOP_ONLY), false))
        assertEquals(AgentAccess.MACHINE, agentAccess(AgentRow(agy, AgentPhoneStatus.DESKTOP_ONLY), true))
        assertEquals(AgentAccess.PHONE, agentAccess(AgentRow(agy, AgentPhoneStatus.READY), false))
        assertEquals(AgentAccess.BOTH, agentAccess(AgentRow(agy, AgentPhoneStatus.NEEDS_SIGN_IN), true))
        for (status in AgentPhoneStatus.entries) {
            assertFalse(agentPickRows(AgentPickerData(agents = listOf(AgentRow(agy, status))), "").single().installable, status.name)
            assertFalse(agentPickRows(AgentPickerData(agents = listOf(AgentRow(agy, status)), where = linked), "").single().installable, status.name)
        }
        // Not on the phone and no computer: listed last, saying why, not under More agents.
        val tab = agentTab(AgentPickerData(agents = listOf(AgentRow(agy, AgentPhoneStatus.DESKTOP_ONLY))), "")
        assertEquals(listOf("antigravity-acp"), tab.unavailable.map { it.id })
        assertTrue(tab.more.isEmpty())
    }

    @Test
    fun `a pick explains first, asks where only while that isn't known, else starts`() {
        val codex = AgentRow(spec("codex-acp"), AgentPhoneStatus.READY)

        assertEquals(AgentStep.Explain, agentStep(codex, data, explained = false))
        assertEquals(AgentStep.Start(AgentPlace.PHONE), agentStep(codex, data, explained = true))
        assertEquals(AgentStep.Where, agentStep(codex, data.copy(where = unlinked), explained = true))
        // A linked project's machine is its default, and the last place is used again: neither is asked.
        assertEquals(AgentStep.Start(AgentPlace("h1")), agentStep(codex, data.copy(where = linked), explained = true))
        val there = AgentPlace("h1", "/Users/sam/app")
        assertEquals(AgentStep.Start(there), agentStep(codex, data.copy(where = unlinked.copy(last = mapOf("codex-acp" to there))), explained = true))
        val onPhone = unlinked.copy(last = mapOf("codex-acp" to AgentPlace.PHONE))
        assertEquals(AgentStep.Start(AgentPlace.PHONE), agentStep(codex, data.copy(where = onPhone), explained = true))
        // Its last place was the phone, where it can't run any more: asked again.
        assertEquals(AgentStep.Where, agentStep(codex.copy(status = AgentPhoneStatus.LINUX_MISSING), data.copy(where = onPhone), explained = true))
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

        val built = agentPickerData(specs, mapOf("claude-acp" to AgentPhoneStatus.READY), s, project, install = null, agentWhere(s, emptyList(), "p1"))

        assertEquals(mac.copy(confirmed = false), built.where.linked)
        assertTrue(built.hasMachines)
        assertFalse(built.explained)
        assertEquals(listOf(AgentPhoneStatus.READY, AgentPhoneStatus.CHECKING), built.agents.map { it.status })
        assertNull(agentWhere(s, emptyList(), null).linked)
    }

    @Test
    fun `each agent's last place comes from its latest chat in the same project, and never a removed machine`() {
        val s = AppSettings(
            sshHosts = listOf(SshHost(id = "h1", alias = "mac-mini", host = "10.0.0.2", user = "sam", fingerprint = "SHA256:x"), SshHost(id = "h2", alias = "nas", host = "10.0.0.3", user = "sam")),
            projectRemotes = mapOf("p2" to ProjectRemote("h1", "/Users/sam/garden")),
        )
        fun chat(id: String, agent: String, project: String?, host: String?, cwd: String, at: Long) = ExternalChatInfo(id, id, project, agent, host, at, cwd)
        val chats = listOf(
            chat("1", "claude-acp", null, "h1", "/Users/sam/app", 10),
            chat("2", "claude-acp", null, null, "/workspace", 5),
            chat("3", "claude-acp", "p1", null, "/workspace/p1", 20),
            chat("4", "codex-acp", null, "gone", "/srv/x", 30),
            chat("5", "codex-acp", null, "h2", "/srv/app", 8),
            chat("6", "codex-acp", "p2", "h1", "/Users/sam/garden", 40),
            chat("7", "opencode", null, "h1", "/Users/sam/old", 3),
        )
        val outside = agentWhere(s, chats, null)
        assertEquals(AgentPlace("h1", "/Users/sam/app"), outside.placeOf("claude-acp"))
        assertEquals(AgentPlace("h2", "/srv/app"), outside.placeOf("codex-acp"))
        assertNull(outside.placeOf("kiro"))
        // Newest first, without the folder a project is linked to.
        assertEquals(mapOf("h1" to listOf("/Users/sam/app", "/Users/sam/old"), "h2" to listOf("/srv/app")), outside.recents)
        assertEquals(listOf(true, false), outside.machines.map { it.confirmed })
        assertEquals(AgentPlace.PHONE, agentWhere(s, chats, "p1").placeOf("claude-acp"))
        assertEquals(AgentPlace("h1"), agentWhere(s, chats, "p2").placeOf("claude-acp"))
    }

    @Test
    fun `Install starts at once with only the phone, and asks where when there are machines`() {
        val installs = mutableListOf<String>()
        val picks = mutableListOf<Pair<String, AgentPlace>>()
        val actions = AgentPickActions(pick = { id, place -> picks += id to place }, install = { installs += it })
        val row = AgentRow(spec("opencode"), AgentPhoneStatus.NOT_INSTALLED)
        assertEquals("install:opencode", startAgentFlow(AgentTap.INSTALL, row, data, actions))
        assertEquals(listOf("opencode"), installs)
        assertEquals("where:opencode", startAgentFlow(AgentTap.INSTALL, row, data.copy(where = unlinked), actions))
        assertEquals("where:opencode", startAgentFlow(AgentTap.PLACE, row, data.copy(where = linked), actions))
        assertEquals(1, installs.size)
        assertTrue(picks.isEmpty())
    }

    @Test
    fun `the place picked is kept while the explanation shows`() {
        val picks = mutableListOf<Pair<String, AgentPlace>>()
        val actions = AgentPickActions(pick = { id, place -> picks += id to place })
        val row = AgentRow(spec("codex-acp"), AgentPhoneStatus.READY)
        val place = AgentPlace("h1", "/Users/sam/my app")
        val flow = placedAgentFlow(row, place, explained = false, actions)!!
        assertEquals("codex-acp", flowAgent(flow))
        assertEquals(place, flowPlace(flow))
        assertNull(flowPlace("explain:codex-acp"))
        assertEquals(AgentPlace.PHONE, flowPlace(placedAgentFlow(row, AgentPlace.PHONE, explained = false, actions)!!))
        assertTrue(picks.isEmpty())
        assertNull(placedAgentFlow(row, place, explained = true, actions))
        assertEquals(listOf("codex-acp" to place), picks)
    }

    @Test
    fun `where to run opens on the last place, the linked folder, or the only place that works`() {
        val app = AgentPlace("h1", "/Users/sam/app")
        val where = unlinked.copy(recents = mapOf("h1" to listOf("/Users/sam/app", "/Users/sam/old")))
        val options = placeOptions(where, null)
        assertEquals(PlaceChoice("h1", null, "/Users/sam/app"), firstChoice(options, app, null, phone = true))
        assertEquals(PlaceChoice(null, null, null), firstChoice(options, null, null, phone = true))
        assertEquals(PlaceChoice("h1", null, "/Users/sam/app"), firstChoice(options, null, null, phone = false))
        val garden = Project("p1", "garden", "projects/garden")
        assertEquals(PlaceChoice("h1", "p1", null), firstChoice(placeOptions(linked, garden), AgentPlace("h1"), "p1", phone = true))
        // Not while its host key isn't confirmed.
        val unconfirmed = AgentWhere(listOf(AgentMachine("h1", "mac-mini", confirmed = false)))
        assertEquals(null, firstChoice(placeOptions(unconfirmed, null), app, null, phone = false).hostId)
    }
}
