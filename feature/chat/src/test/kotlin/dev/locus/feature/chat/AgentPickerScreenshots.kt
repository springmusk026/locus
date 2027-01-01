package dev.locus.feature.chat

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.Project
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import dev.locus.feature.chat.agents.AgentMachine
import dev.locus.feature.chat.agents.AgentRow
import dev.locus.feature.chat.agents.ExternalChatActions
import dev.locus.feature.chat.agents.ExternalChatHeader
import dev.locus.feature.chat.agents.ExternalChatScreen
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.MachineAgentState
import dev.locus.feature.chat.agents.AgentWhere
import dev.locus.feature.chat.agents.PlaceSheet
import dev.locus.feature.chat.agents.placeOptions
import org.junit.Test

/**
 * Coding agents where models are picked (docs/design/unified-agent-chats.md, "Picking an agent" and "Slash commands"):
 * the model sheet's card in each state, a temporary chat's, the `/` words in a Locus chat and `/acp` in an agent chat.
 */
class AgentPickerScreenshots : ScreenshotTest() {
    private val two = listOf(Variant.Light360, Variant.Dark360)

    private fun spec(id: String) = AgentCatalog.find(id, emptyList())!!
    private val custom = ExternalAgentSpec.custom(CustomAgent("custom-1", "Goose", "goose acp"))
    private val mac = AgentMachine("h1", "mac-mini", "/Users/sam/garden-app")
    private val garden = Project("p1", "garden-app", "projects/garden-app", memoryScope = MemoryScope.PROJECT_ONLY)

    private val agents = listOf(
        AgentRow(spec("claude-acp"), AgentPhoneStatus.READY),
        AgentRow(spec("codex-acp"), AgentPhoneStatus.NEEDS_SIGN_IN),
        AgentRow(spec("opencode"), AgentPhoneStatus.NOT_INSTALLED),
        AgentRow(spec("kiro"), AgentPhoneStatus.CHECKING),
        AgentRow(spec("github-copilot-cli"), AgentPhoneStatus.INSTALLED),
        AgentRow(AgentCatalog.builtInFor(x86 = true).first { it.id == "antigravity-acp" }, AgentPhoneStatus.DESKTOP_ONLY),
        AgentRow(custom, AgentPhoneStatus.INSTALLED),
    )
    private val data = AgentPickerData(agents = agents, project = garden)

    private val anywhere = AgentWhere(
        machines = listOf(AgentMachine("h1", "mac-mini"), AgentMachine("h2", "build-server"), AgentMachine("h3", "nas", confirmed = false)),
        recents = mapOf("h1" to listOf("/Users/sam/garden-app", "/Users/sam/work/billing")),
        last = mapOf("codex-acp" to AgentPlace.PHONE),
        states = mapOf(MachineAgent("codex-acp", "h1") to MachineAgentState(MachineAgentState.Status.READY), MachineAgent("claude-acp", "h1") to MachineAgentState(MachineAgentState.Status.READY)),
    )

    @androidx.compose.runtime.Composable
    private fun sheet(data: AgentPickerData, settings: ComposerSettings = Fx.settings, first: Boolean = false) = ModelSheet(
        settings.copy(agents = data), onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onDismiss = {},
        agents = data, agentActions = AgentPickActions(), onAgent = { _, _ -> }, agentsFirst = first,
    )

    /**
     * An empty chat's Coding agents tab: ready first, then needs sign-in and checking, OpenCode under More agents, and
     * Antigravity, which needs a computer, last. (The agents are a tab of their own now, so the case opens on it.)
     */
    @Test
    fun card() = snap("sheet-model-agents", heightDp = 1600, variants = two + Variant.Font200) { sheet(data, first = true) }

    /** Home with machines: some agents have a place already, the rest ask; the server button changes it. */
    @Test
    fun places() = placesSheet("")

    /** Long names of the two kinds, and right to left with English agent names. */
    @Test
    @org.robolectric.annotation.Config(qualifiers = "+es")
    fun placesSpanish() = placesSheet("-es")

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun placesArabic() = placesSheet("-ar")

    private fun placesSheet(language: String) = snap("sheet-model-agents-places$language", heightDp = 1700, variants = two + Variant.Font200) {
        sheet(data.copy(project = null, where = anywhere, home = true, chosen = "claude-acp", chosenPlace = AgentPlace("h1", "/Users/sam/garden-app")), first = true)
    }

    /** `/acp` in a project linked to a computer: its machine is every agent's place there. */
    @Test
    fun linked() = snap("sheet-model-agents-linked", heightDp = 1800, variants = two) {
        sheet(data.copy(where = AgentWhere(listOf(mac)), startsNew = true), first = true)
    }

    /** Linux not set up, a computer elsewhere: each phone agent is disabled with Set up Linux. */
    @Test
    fun linuxMissing() = snap("sheet-model-agents-linux-missing", heightDp = 1800, variants = two) {
        val missing = agents.map { if (it.spec.runsOnPhone) it.copy(status = AgentPhoneStatus.LINUX_MISSING) else it }
        sheet(AgentPickerData(agents = missing, where = AgentWhere(listOf(mac.copy(folder = null)))), first = true)
    }

    /** Nowhere for an agent to run yet: the card offers setting one up. */
    @Test
    fun nowhere() = snap("sheet-model-agents-nowhere", heightDp = 1300, variants = two) {
        sheet(AgentPickerData(agents = agents.filterNot { it.spec.custom }.map { it.copy(status = AgentPhoneStatus.LINUX_MISSING) }), first = true)
    }

    /** A temporary chat: the card says why agents can't be picked, and every row is disabled. */
    @Test
    fun temporary() = snap("sheet-model-agents-temporary", heightDp = 1800, variants = two + Variant.Font200) {
        sheet(data, Fx.settings.copy(controls = Fx.controls.copy(temporary = true)), first = true)
    }

    /** Home with Claude Code picked: the bar shows its pill instead of the model's. */
    @Test
    fun homePill() = snap("composer-home-agent", heightDp = 300, variants = two) {
        val home = data.copy(chosen = "claude-acp", home = true, project = null)
        LocusComposer(
            text = "Fix the flaky test", onTextChange = {}, settings = Fx.settings.copy(agents = home),
            actions = ComposerActions(agents = AgentPickActions()), sheet = null, onSheet = {}, onSend = {}, imeSend = true,
        )
    }

    /** `/co` in a Locus chat: Codex and Copilot with their state, after Locus's own commands. */
    @Test
    fun slash() = snap("composer-slash-agents", heightDp = 700, variants = two + Variant.Font200) {
        LocusComposer(
            text = "/co", onTextChange = {}, settings = Fx.settings.copy(agents = data),
            actions = ComposerActions(agents = AgentPickActions()), sheet = null, onSheet = {}, onSend = {}, onAsideChange = {},
        )
    }

    /** A bare `/`: `/acp` with Locus's commands. */
    @Test
    fun slashBare() = snap("composer-slash-acp", heightDp = 900, variants = two) {
        LocusComposer(
            text = "/", onTextChange = {}, settings = Fx.settings.copy(agents = data),
            actions = ComposerActions(agents = AgentPickActions()), sheet = null, onSheet = {}, onSend = {}, onAsideChange = {},
        )
    }

    /** `/acp` in Claude Code's chat: the other agents to switch to. */
    @Test
    fun externalAcp() = snap("external-slash-acp", heightDp = 900, variants = two + Variant.Font200) {
        val header = ExternalChatHeader("Port the API routes to Hono", spec("claude-acp"), ExternalWhere.Phone("projects/garden-app"))
        ExternalChatScreen(
            header, true, ExternalChatState(phase = ExternalPhase.Ready), emptyMap(), null, ExternalChatActions(),
            initialText = "/acp", others = agents.filterNot { it.spec.id == "claude-acp" },
        )
    }

    /** An empty Locus chat just turned into Codex's: it can still go back to Locus. */
    @Test
    fun adopted() = snap("external-adopted", variants = two) {
        val header = ExternalChatHeader("New chat", spec("codex-acp"), ExternalWhere.Phone("projects/garden-app"), adopted = true)
        ExternalChatScreen(header, true, ExternalChatState(phase = ExternalPhase.Ready), emptyMap(), null, ExternalChatActions())
    }

    /** Where Codex runs, for a project linked to a computer. */
    @Test
    fun where() = snap("sheet-agent-where", heightDp = 900, variants = two) {
        val where = AgentWhere(listOf(mac))
        PlaceSheet(AgentRow(spec("codex-acp"), AgentPhoneStatus.READY), placeOptions(where, garden), where, garden.id, AgentPlace("h1"), "Start", onDismiss = {}, onInstall = {}) {}
    }

    /** Outside projects: the folder used last on the machine, others used there, and Browse. */
    @Test
    fun whereMachine() = snap("sheet-agent-where-machine", heightDp = 1200, variants = two + Variant.Font200) {
        PlaceSheet(AgentRow(spec("codex-acp"), AgentPhoneStatus.READY), placeOptions(anywhere, null), anywhere, null, AgentPlace("h1", "/Users/sam/garden-app"), "Start", onDismiss = {}, onInstall = {}) {}
    }

    /** Not on the phone yet, and nothing used before: Install here, or pick a machine; one still has its host key to confirm. */
    @Test
    fun whereFirst() = snap("sheet-agent-where-first", heightDp = 900, variants = two) {
        PlaceSheet(AgentRow(spec("opencode"), AgentPhoneStatus.NOT_INSTALLED), placeOptions(anywhere, null), anywhere, null, null, "Start", onDismiss = {}, onInstall = {}) {}
    }
}
