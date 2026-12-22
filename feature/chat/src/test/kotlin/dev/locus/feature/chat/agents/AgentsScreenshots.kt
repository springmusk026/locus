package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.Project
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** The Agents screen (docs/design/external-agents.md): the list, an agent's sheet, starting a chat, installing, a custom agent. */
class AgentsScreenshots : ScreenshotTest() {
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L
    private val two = listOf(Variant.Light360, Variant.Dark360)

    private fun spec(id: String) = AgentCatalog.find(id, emptyList())!!
    private val custom = ExternalAgentSpec.custom(CustomAgent("custom-1", "Goose", "goose acp"))

    private val garden = Project("p1", "garden-app", "projects/garden-app", memoryScope = MemoryScope.PROJECT_ONLY)
    private val notes = Project("p2", "notes-site", "projects/notes-site", memoryScope = MemoryScope.PROJECT_ONLY)

    private val state = AgentsUiState(
        agents = listOf(
            AgentRow(spec("claude-acp"), AgentPhoneStatus.READY),
            AgentRow(spec("codex-acp"), AgentPhoneStatus.NEEDS_SIGN_IN),
            AgentRow(spec("opencode"), AgentPhoneStatus.NOT_INSTALLED),
            AgentRow(spec("kiro"), AgentPhoneStatus.RUNNING),
            AgentRow(spec("github-copilot-cli"), AgentPhoneStatus.CHECKING_SIGN_IN),
            AgentRow(spec("antigravity-acp"), AgentPhoneStatus.NEEDS_SIGN_IN),
            AgentRow(custom, AgentPhoneStatus.INSTALLED),
        ),
        chats = listOf(
            AgentChatRow("c1", "Port the API routes to Hono", "claude-acp", "Claude", null, "garden-app", now - 2 * hour),
            AgentChatRow("c2", "Why is the build slow?", "codex-acp", "Codex", "mac-mini", "garden-app", now - 26 * hour),
        ),
        projects = listOf(garden, notes),
        machines = mapOf("p1" to AgentMachine("h1", "mac-mini", "/Users/sam/garden-app")),
        explained = true,
        loaded = true,
    )

    @Test
    fun list() = snap("agents-list", heightDp = 1500) { AgentsScreen(state, null, null, AgentsActions()) }

    @Test
    fun listLinuxMissing() = snap("agents-list-linux-missing", variants = two) {
        // Antigravity can't be installed on the phone (#780): without Linux it's SSH only, as ExternalAgents.statusOf says.
        val noLinux = { r: AgentRow -> if (r.spec.phoneWithdrawn) AgentPhoneStatus.DESKTOP_ONLY else AgentPhoneStatus.LINUX_MISSING }
        AgentsScreen(state.copy(agents = state.agents.map { if (it.spec.runsOnPhone && !it.spec.custom) it.copy(status = noLinux(it)) else it }, chats = emptyList()), null, null, AgentsActions())
    }

    @Test
    fun claudeNotInstalled() = snap("agents-sheet-claude-not-installed", heightDp = 1400, variants = two) {
        AgentsScreen(state.copy(agents = listOf(AgentRow(spec("claude-acp"), AgentPhoneStatus.NOT_INSTALLED))), null, null, AgentsActions(), initialSheet = "details:claude-acp")
    }

    @Test
    fun codexSignIn() = snap("agents-sheet-codex-sign-in", heightDp = 1400, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "details:codex-acp")
    }

    @Test
    fun copilot() = snap("agents-sheet-copilot", heightDp = 1300, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "details:github-copilot-cli")
    }

    @Test
    fun antigravity() = snap("agents-sheet-antigravity", heightDp = 1200, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "details:antigravity-acp")
    }

    /** Antigravity not on the phone: Google withdrew its build for Locus's Linux (#780), so the sheet says why, with no Install. */
    @Test
    fun antigravityWithdrawn() = snap("agents-sheet-antigravity-withdrawn", heightDp = 1200, variants = two) {
        AgentsScreen(state.copy(agents = listOf(AgentRow(spec("antigravity-acp"), AgentPhoneStatus.DESKTOP_ONLY))), null, null, AgentsActions(), initialSheet = "details:antigravity-acp")
    }

    @Test
    fun earlierSessions() = snap("agents-sheet-sessions", heightDp = 900, variants = two) {
        val sessions = SessionsUi.Loaded(
            listOf(
                AcpSessionInfo("s1", "/workspace/projects/garden-app", "Port the API routes to Hono", "2026-12-07T14:20:00Z"),
                AcpSessionInfo("s2", "/workspace/projects/garden-app", null, "2026-12-05T09:02:00Z"),
            ),
            next = "c2",
        )
        AgentsScreen(state, null, "p1", AgentsActions(), sessions = sessions, initialSheet = "sessions:claude-acp")
    }

    @Test
    fun explain() = snap("agents-sheet-explain", heightDp = 1000) {
        AgentsScreen(state.copy(explained = false), null, null, AgentsActions(), initialSheet = "explain:claude-acp")
    }

    @Test
    fun start() = snap("agents-sheet-start", heightDp = 1100, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "start:claude-acp")
    }

    @Test
    fun startInProject() = snap("agents-sheet-start-project", heightDp = 900, variants = two) {
        AgentsScreen(state, null, "p1", AgentsActions(), initialSheet = "start:antigravity-acp")
    }

    @Test
    fun customAgent() = snap("agents-sheet-custom", heightDp = 900, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "custom:")
    }

    @Test
    fun installing() = snap("agents-install-running", heightDp = 1000, variants = two) {
        val log = "fetch https://dl-cdn.alpinelinux.org/alpine/v3.22/main/aarch64/APKINDEX.tar.gz\n(1/4) Installing libgcc (14.2.0-r6)\n(2/4) Installing libstdc++ (14.2.0-r6)\n(3/4) Installing ripgrep (14.1.1-r0)\nOK: 412 MiB in 96 packages"
        AgentsScreen(state, AgentInstall("claude-acp", 2, 2, log), null, AgentsActions())
    }

    @Test
    fun installFailed() = snap("agents-install-failed", heightDp = 1000, variants = two) {
        val log = "curl: (6) Could not resolve host: github.com"
        AgentsScreen(state, AgentInstall("opencode", 1, 1, log, AgentInstall.Result.FAILED), null, AgentsActions())
    }

    @Test
    fun installDone() = snap("agents-install-done", heightDp = 1100, variants = two) {
        AgentsScreen(state, AgentInstall("claude-acp", 2, 2, (1..20).joinToString("\n") { "($it/20) Installing package-$it (1.0-r0)" }, AgentInstall.Result.DONE, signedIn = false), null, AgentsActions())
    }

    @Test
    fun opencodeNoSignIn() = snap("agents-sheet-opencode-free-models", heightDp = 1300, variants = two) {
        AgentsScreen(
            state.copy(agents = listOf(AgentRow(spec("opencode"), AgentPhoneStatus.READY_NO_SIGN_IN))),
            null,
            null,
            AgentsActions(),
            initialSheet = "details:opencode",
        )
    }

    @Test
    fun opencodeInstallDone() = snap("agents-install-done-opencode", heightDp = 1100, variants = two) {
        val log = "OK: 412 MiB in 96 packages"
        AgentsScreen(state, AgentInstall("opencode", 2, 2, log, AgentInstall.Result.DONE, signedIn = false), null, AgentsActions())
    }
}
