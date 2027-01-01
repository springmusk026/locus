package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.AgentSignIns
import dev.locus.core.data.acp.LoginPrompt
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.MachineAgentState
import dev.locus.core.data.acp.MachineFolder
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
            AgentChatRow("c3", "", "claude-acp", "Claude", null, null, now - 50 * hour, redacted = true),
        ),
        projects = listOf(garden, notes),
        machines = mapOf("p1" to AgentMachine("h1", "mac-mini", "/Users/sam/garden-app")),
        where = mapOf(
            null to machines(),
            "p1" to machines(linked = "/Users/sam/garden-app"),
        ),
        explained = true,
        loaded = true,
    )

    /** Two machines and one whose host key isn't confirmed; Claude is ready on the first, Codex needs setting up there. */
    private fun machines(linked: String? = null) = AgentWhere(
        machines = listOf(AgentMachine("h1", "mac-mini", linked), AgentMachine("h2", "build-server"), AgentMachine("h3", "nas", confirmed = false)),
        recents = mapOf("h1" to listOf("/Users/sam/work/billing")),
        last = mapOf("codex-acp" to AgentPlace("h1", "/Users/sam/work/billing")),
        states = mapOf(
            MachineAgent("claude-acp", "h1") to MachineAgentState(MachineAgentState.Status.READY),
            MachineAgent("claude-acp", "h2") to MachineAgentState(MachineAgentState.Status.UNREACHABLE, message = "Couldn't connect to build-server (192.0.2.10:22): connection timed out."),
        ),
    )

    private fun onMachine(status: MachineAgentState.Status?, id: String = "codex-acp", message: String = "", denied: Boolean = false): AgentsUiState {
        val seen = mapOf(MachineAgent(id, "h1") to MachineAgentState(status, checking = status == null, message = message))
        return state.copy(where = mapOf(null to machines().copy(states = seen)), deniedIn = if (denied) setOf(null) else emptySet())
    }

    @Test
    fun machineMissing() = snap("agents-machine-not-installed", heightDp = 800, variants = two + Variant.Font200) {
        AgentsScreen(onMachine(MachineAgentState.Status.NOT_INSTALLED), null, null, AgentsActions(), initialSheet = "machine:codex-acp:h1")
    }

    @Test
    fun machineSignIn() = snap("agents-machine-needs-sign-in", heightDp = 800, variants = two) {
        AgentsScreen(onMachine(MachineAgentState.Status.NEEDS_SIGN_IN), null, null, AgentsActions(), initialSheet = "machine:codex-acp:h1")
    }

    @Test
    fun machineReady() = snap("agents-machine-ready", heightDp = 800, variants = two) {
        AgentsScreen(onMachine(MachineAgentState.Status.READY), null, null, AgentsActions(), initialSheet = "machine:codex-acp:h1")
    }

    @Test
    fun machineRefused() = snap("agents-machine-refused", heightDp = 800, variants = two) {
        AgentsScreen(onMachine(MachineAgentState.Status.REFUSED, message = "mac-mini rejected the login for sam."), null, null, AgentsActions(), initialSheet = "machine:codex-acp:h1")
    }

    @Test
    fun machineDenied() = snap("agents-machine-denied", heightDp = 1000, variants = two + Variant.Font200) {
        AgentsScreen(onMachine(null, denied = true), null, null, AgentsActions(), initialSheet = "machine:codex-acp:h1")
    }

    @Test
    fun machineInstalling() = snap("agents-machine-installing", heightDp = 900, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), machineInstall = AgentInstall("codex-acp", 1, 1, "npm http fetch GET 200 https://registry.npmjs.org/@agentclientprotocol%2fcodex-acp 312ms", hostId = "h1"))
    }

    @Test
    fun machineInstallFailed() = snap("agents-machine-install-failed", heightDp = 1100, variants = two + Variant.Font200) {
        val log = "npm error code EACCES\nnpm error syscall mkdir\nnpm error path /usr/local/lib/node_modules/@agentclientprotocol\nnpm error errno -13"
        AgentsScreen(state, null, null, AgentsActions(), machineInstall = AgentInstall("codex-acp", 1, 1, log, AgentInstall.Result.FAILED, exitCode = 243, hostId = "h1"))
    }

    @Test
    fun machineInstallStopped() = snap("agents-machine-install-stopped", heightDp = 900, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), machineInstall = AgentInstall("codex-acp", 1, 1, "", AgentInstall.Result.CANCELLED, hostId = "h1", mayStillRun = true))
    }

    @Test
    fun machineSignInSheet() = snap("agents-machine-sign-in", heightDp = 900, variants = two) {
        val prompt = LoginPrompt(url = "https://auth.openai.com/codex/device", code = "ABCD-12345")
        AgentsScreen(
            onMachine(MachineAgentState.Status.NEEDS_SIGN_IN), null, null, AgentsActions(), initialSheet = "machinesignin:codex-acp:h1",
            signIn = AgentSignIn("codex-acp", AgentSignIn.Phase.Waiting, prompt, hostId = "h1"),
        )
    }

    @Test
    fun machineSignInStopped() = snap("agents-machine-sign-in-stopped", heightDp = 900, variants = two + Variant.Font200) {
        AgentsScreen(
            onMachine(MachineAgentState.Status.NEEDS_SIGN_IN), null, null, AgentsActions(), initialSheet = "machinesignin:codex-acp:h1",
            signIn = AgentSignIn("codex-acp", AgentSignIn.Phase.Cancelled, hostId = "h1", mayStillRun = true),
        )
    }

    @Test
    fun machineSignInTimedOut() = snap("agents-machine-sign-in-timed-out", heightDp = 900, variants = two) {
        AgentsScreen(
            onMachine(MachineAgentState.Status.NEEDS_SIGN_IN), null, null, AgentsActions(), initialSheet = "machinesignin:codex-acp:h1",
            signIn = AgentSignIn("codex-acp", AgentSignIn.Phase.Failed(AgentSignIns.TIMED_OUT), hostId = "h1", mayStillRun = true),
        )
    }

    @Test
    fun folders() = snap("agents-machine-folders", heightDp = 1000, variants = two + Variant.Font200) {
        val folder = MachineFolder("/Users/sam", listOf("Desktop", "Documents", "garden-app", "work", ".config"), home = true)
        MachineFolderSheet(AgentMachine("h1", "mac-mini"), FolderUi(folder, loading = false), {}, {}, {}, {})
    }

    @Test
    fun foldersFailed() = snap("agents-machine-folders-failed", heightDp = 700, variants = two) {
        MachineFolderSheet(AgentMachine("h1", "mac-mini"), FolderUi(null, loading = false, error = "The host key of mac-mini isn't the one you confirmed.", refused = true), {}, {}, {}, {})
    }

    @Test
    fun list() = snap("agents-list", heightDp = 1500) { AgentsScreen(state, null, null, AgentsActions()) }

    @Test
    fun listLinuxMissing() = snap("agents-list-linux-missing", variants = two) {
        // As ExternalAgents.statusOf says, without Linux: one with no build for this phone is SSH only.
        val noLinux = { r: AgentRow -> if (r.spec.phoneWithdrawn) AgentPhoneStatus.DESKTOP_ONLY else AgentPhoneStatus.LINUX_MISSING }
        AgentsScreen(state.copy(agents = state.agents.map { if (it.spec.runsOnPhone && !it.spec.custom) it.copy(status = noLinux(it)) else it }, chats = emptyList()), null, null, AgentsActions())
    }

    @Test
    fun claudeNotInstalled() = snap("agents-sheet-claude-not-installed", heightDp = 1400, variants = two) {
        AgentsScreen(state.copy(agents = listOf(AgentRow(spec("claude-acp"), AgentPhoneStatus.NOT_INSTALLED))), null, null, AgentsActions(), initialSheet = "details:claude-acp")
    }

    /** At a large font how the agent stands on each machine is under the machine's name, in full. */
    @Test
    fun machinesLargeFont() = snap("agents-sheet-machines", heightDp = 2600, variants = listOf(Variant.Font200)) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "details:claude-acp")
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

    /** Antigravity on an x86_64 device, which Google has no build for: the sheet says why, with no Install. */
    @Test
    fun antigravityWithdrawn() = snap("agents-sheet-antigravity-withdrawn", heightDp = 1200, variants = two) {
        AgentsScreen(state.copy(agents = listOf(AgentRow(AgentCatalog.builtInFor(x86 = true).first { it.id == "antigravity-acp" }, AgentPhoneStatus.DESKTOP_ONLY))), null, null, AgentsActions(), initialSheet = "details:antigravity-acp")
    }

    /** On a 64-bit ARM phone it installs: Google's build for Android. */
    @Test
    fun antigravityNotInstalled() = snap("agents-sheet-antigravity-not-installed", heightDp = 1200, variants = two) {
        AgentsScreen(state.copy(agents = listOf(AgentRow(spec("antigravity-acp"), AgentPhoneStatus.NOT_INSTALLED))), null, null, AgentsActions(), initialSheet = "details:antigravity-acp")
    }

    @Test
    fun antigravityGone() = snap("agents-install-gone", heightDp = 900, variants = two) {
        val log = "Google no longer has this version of Antigravity at its address (HTTP 404)."
        AgentsScreen(state, AgentInstall("antigravity-acp", 2, 2, log, AgentInstall.Result.FAILED, exitCode = ExternalAgentSpec.GONE_EXIT), null, AgentsActions())
    }

    @Test
    fun earlierSessions() = snap("agents-sheet-sessions", heightDp = 900, variants = two) {
        val sessions = SessionsUi.Loaded(
            listOf(
                AcpSessionInfo("s1", "/workspace/projects/garden-app", "Port the API routes to Hono", "2026-12-07T14:20:00Z"),
                AcpSessionInfo("s2", "/workspace/projects/garden-app", null, "2026-12-05T09:02:00Z"),
                AcpSessionInfo("s3", "/workspace/projects/garden-app", null, "2026-12-04T09:02:00Z", locked = true),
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

    /** Ready on its free models, on the phone and on a machine: the chip has little room, so the row says it (it was cut to "Ready · free m…"). */
    @Test
    fun freeModels() = snap("agents-list-free-models", heightDp = 700, variants = two + Variant.Font200) { AgentsScreen(freeState, null, null, AgentsActions()) }

    @Test
    fun freeModelsMachine() = snap("agents-sheet-free-models-machine", heightDp = 1500, variants = two + Variant.Font200) {
        AgentsScreen(freeState, null, null, AgentsActions(), initialSheet = "details:opencode")
    }

    private val freeState = state.copy(
        agents = listOf(AgentRow(spec("opencode"), AgentPhoneStatus.READY_NO_SIGN_IN), AgentRow(spec("claude-acp"), AgentPhoneStatus.READY)),
        chats = emptyList(),
        where = mapOf(null to machines().copy(states = mapOf(MachineAgent("opencode", "h1") to MachineAgentState(MachineAgentState.Status.READY_NO_SIGN_IN)))),
    )

    @Test
    fun opencodeInstallDone() = snap("agents-install-done-opencode", heightDp = 1100, variants = two) {
        val log = "OK: 412 MiB in 96 packages"
        AgentsScreen(state, AgentInstall("opencode", 2, 2, log, AgentInstall.Result.DONE, signedIn = false), null, AgentsActions())
    }

    /** Claude too old on the phone and on a machine. */
    private val old = state.copy(
        agents = listOf(AgentRow(spec("claude-acp"), AgentPhoneStatus.READY, version = "0.117.1"), AgentRow(spec("codex-acp"), AgentPhoneStatus.READY)),
        chats = emptyList(),
        where = mapOf(null to machines().copy(states = mapOf(MachineAgent("claude-acp", "h1") to MachineAgentState(MachineAgentState.Status.READY, version = "0.117.1")))),
    )

    @Test
    fun oldVersion() = snap("agents-list-old-version", heightDp = 600, variants = two + Variant.Font200) { AgentsScreen(old, null, null, AgentsActions()) }

    @Test
    fun oldVersionSheet() = snap("agents-sheet-old-version", heightDp = 1500, variants = two + Variant.Font200) {
        AgentsScreen(old, null, null, AgentsActions(), initialSheet = "details:claude-acp")
    }

    @Test
    fun oldVersionMachine() = snap("agents-machine-old-version", heightDp = 900, variants = two + Variant.Font200) {
        AgentsScreen(old, null, null, AgentsActions(), initialSheet = "machine:claude-acp:h1")
    }
}
