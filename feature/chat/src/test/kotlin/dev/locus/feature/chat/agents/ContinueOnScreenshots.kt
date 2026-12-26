package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentMoves
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.MachineAgentState
import dev.locus.core.data.acp.MoveFiles
import dev.locus.core.data.acp.MovePlan
import dev.locus.core.data.acp.MoveProblem
import dev.locus.core.data.acp.MoveRun
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** "Continue on…" (docs/design/external-agents.md): the review in every state, and what both chats show afterwards. */
class ContinueOnScreenshots : ScreenshotTest() {
    private val all = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val note = "This work was started in another session with Claude Code, in /workspace/projects/garden-app on the user's phone. This is a new session, in ~/locus/garden-app: you have this note, not that conversation.\n\n" +
        "## The user's first request\nMove the API from Express to Hono, keep the tests green\n\n## The latest messages\nUser: Now the auth routes\n\nClaude Code: The auth routes are ported. Should /logout answer 204 or 200?\n\n## Files changed\n- src/api/app.ts\n- src/api/auth.ts"
    private val up = MovePlan(note, MoveFiles.SYNC_UP, secrets = listOf(".env", "keys/server.pem"), stays = listOf(".git", "node_modules", "media/demo.mp4"))
    private val none = MovePlan(note, MoveFiles.NONE, changed = (1..11).map { "src/api/route$it.ts" })
    private val request = AgentMoves.Request(AgentPlace("h1", null), note)

    private fun ready(status: MachineAgentState.Status = MachineAgentState.Status.READY) = AgentThere(AgentPhoneStatus.READY, MachineAgentState(status, checkedAt = 1))

    @Composable
    private fun Review(
        plan: ContinuePlan = ContinuePlan.Ready(up), there: AgentThere = ready(), machine: String? = "Mac mini", from: String? = null,
        working: Boolean = false, queued: Int = 0, run: MoveRun? = null,
    ) = ContinueOnSheet(ContinueReview(claude, machine, if (machine == null) "/workspace/projects/garden-app" else "~/locus/garden-app", there, from, working, queued, plan, run), ContinueActions())

    @Test
    fun review() = snap("continue-on-review", heightDp = 1400, variants = all) { Review() }

    @Test
    fun workingWithQueue() = snap("continue-on-working", heightDp = 1500, variants = all) { Review(working = true, queued = 2) }

    @Test
    fun otherFolder() = snap("continue-on-other-folder", heightDp = 1400, variants = all) { Review(ContinuePlan.Ready(none), from = "Studio") }

    @Test
    fun toPhoneNeedsSignIn() = snap("continue-on-phone-sign-in", heightDp = 1400, variants = all) {
        Review(ContinuePlan.Ready(MovePlan(note, MoveFiles.SYNC_DOWN)), AgentThere(AgentPhoneStatus.NEEDS_SIGN_IN, null), machine = null, from = "Mac mini")
    }

    @Test
    fun notInstalled() = snap("continue-on-not-installed", heightDp = 1400, variants = all) { Review(there = ready(MachineAgentState.Status.NOT_INSTALLED), run = MoveRun(request, MoveRun.Step.CHECKING, MoveProblem.NotReady)) }

    @Test
    fun checking() = snap("continue-on-checking", variants = all) { Review(ContinuePlan.Loading, AgentThere(AgentPhoneStatus.READY, MachineAgentState(checking = true))) }

    @Test
    fun unreachable() = snap("continue-on-unreachable", heightDp = 1400, variants = all) { Review(there = AgentThere(AgentPhoneStatus.READY, MachineAgentState(MachineAgentState.Status.UNREACHABLE, checkedAt = 1, message = "No route to host"))) }

    @Test
    fun noNote() = snap("continue-on-no-note", variants = all) { Review(ContinuePlan.Failed("The vault can't be opened.")) }

    @Test
    fun stopping() = snap("continue-on-stopping", variants = all) { Review(from = "Studio", run = MoveRun(request, MoveRun.Step.STOPPING)) }

    @Test
    fun oldAway() = snap("continue-on-old-away", heightDp = 1400, variants = all) { Review(from = "Studio", run = MoveRun(request, MoveRun.Step.CHECKING, MoveProblem.OldAway("Connection timed out"))) }

    @Test
    fun conflicts() = snap("continue-on-conflicts", heightDp = 1400, variants = all) { Review(run = MoveRun(request, MoveRun.Step.FILES, MoveProblem.Files(listOf("src/api/app.ts"), listOf("notes/plan.md"), up = true))) }

    @Test
    fun stillThere() = snap("continue-on-still-there", heightDp = 1400, variants = all) { Review(from = "Studio", run = MoveRun(request, MoveRun.Step.STOPPING, MoveProblem.StillThere)) }

    @Test
    fun stillSending() = snap("continue-on-still-sending", heightDp = 1400, variants = all) { Review(run = MoveRun(request, MoveRun.Step.CHECKING, MoveProblem.Sending)) }

    @Test
    fun place() = snap("continue-on-place", variants = all) {
        val where = AgentWhere(listOf(AgentMachine("h1", "Mac mini", "/Users/sam/garden-app")))
        PlaceSheet(
            AgentRow(claude, AgentPhoneStatus.READY), placeOptions(where, null), where, null, AgentPlace.PHONE, "Next", title = "Continue on…",
            isCurrent = { it.hostId == null }, onDismiss = {}, onInstall = {},
        ) {}
    }

    private fun chat(vararg items: ExternalItem) = ExternalChatState(phase = ExternalPhase.Ready, transcript = ExternalTranscript(items = items.toList(), next = items.size))

    private val asked = arrayOf(ExternalItem.User("u0", "Now the auth routes", 0), ExternalItem.Agent("a1", "The auth routes are ported. Should /logout answer 204 or 200?"))

    @Test
    fun oldChat() = snap("continue-on-old-chat", heightDp = 900, variants = all) {
        ExternalChatScreen(
            ExternalChatHeader("Port the API routes to Hono", claude, ExternalWhere.Phone("projects/garden-app")), true,
            chat(*asked, ExternalItem.Handoff("m2", "c2", from = false, machine = "Mac mini")), emptyMap(), null, ExternalChatActions(),
        )
    }

    @Test
    fun newChat() = snap("continue-on-new-chat", heightDp = 900, variants = all) {
        ExternalChatScreen(
            ExternalChatHeader("Port the API routes to Hono", claude, ExternalWhere.Ssh("h1", "Mac mini", "/Users/sam/garden-app")), true,
            chat(ExternalItem.Handoff("m0", "c1", from = true, note = note)), emptyMap(), null, ExternalChatActions(),
        )
    }

    @Test
    fun newChatOldMayRun() = snap("continue-on-new-chat-may-run", heightDp = 1100, variants = all) {
        ExternalChatScreen(
            ExternalChatHeader("Port the API routes to Hono", claude, ExternalWhere.Phone("projects/garden-app")), true,
            chat(ExternalItem.Handoff("m0", "c1", from = true, machine = "Studio", note = note, told = "s1", mayStillRun = true), *asked), emptyMap(), null, ExternalChatActions(),
        )
    }
}
