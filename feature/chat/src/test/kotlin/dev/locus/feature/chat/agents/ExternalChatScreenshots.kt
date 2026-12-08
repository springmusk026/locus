package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpAuthMethod
import dev.locus.core.data.acp.AcpMode
import dev.locus.core.data.acp.AcpModes
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpPlanEntry
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** A chat with an external agent (docs/design/external-agents.md, "The chat"): working, asking, finished, and each way it can stop. */
class ExternalChatScreenshots : ScreenshotTest() {
    private val two = listOf(Variant.Light360, Variant.Dark360)
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val codex = AgentCatalog.builtIn.first { it.id == "codex-acp" }
    private val phone = ExternalChatHeader("Port the API routes to Hono", claude, ExternalWhere.Phone("projects/garden-app"))
    private val mac = ExternalChatHeader("Why is the build slow?", codex, ExternalWhere.Ssh("h1", "mac-mini", "/Users/sam/garden-app"))

    private val before = "import express from \"express\"\n\nconst app = express()\napp.get(\"/health\", (_req, res) => res.send(\"ok\"))\n\nexport default app\n"
    private val after = "import { Hono } from \"hono\"\n\nconst app = new Hono()\napp.get(\"/health\", (c) => c.text(\"ok\"))\n\nexport default app\n"

    private val read = AcpToolCall("t1", "Read src/api/app.ts", AcpToolKind.READ, AcpToolStatus.COMPLETED, locations = listOf("/workspace/projects/garden-app/src/api/app.ts"))
    private val edit = AcpToolCall(
        "t2", "Edit src/api/app.ts", AcpToolKind.EDIT, AcpToolStatus.COMPLETED,
        content = listOf(AcpToolContent.Diff("/workspace/projects/garden-app/src/api/app.ts", before, after)),
        locations = listOf("/workspace/projects/garden-app/src/api/app.ts"),
    )
    private val test = AcpToolCall("t3", "npm test", AcpToolKind.EXECUTE, AcpToolStatus.IN_PROGRESS, input = "npm test -- --run src/api")

    private val transcript = ExternalTranscript(
        items = listOf(
            ExternalItem.User("u0", "Move the API in src/api from Express to Hono, keep the tests green", 0),
            ExternalItem.Thought("h1", "The app is small: one file wires the routes. Start with /health, then run the tests."),
            ExternalItem.Tool("c2", read),
            ExternalItem.Agent("a3", "The routes are all in `src/api/app.ts`. I'll switch the app to **Hono** first and keep the handlers as they are."),
            ExternalItem.Tool("c4", edit),
            ExternalItem.Tool("c5", test),
        ),
        plan = listOf(
            AcpPlanEntry("Switch the app to Hono", "completed"),
            AcpPlanEntry("Port the 14 routes", "in_progress"),
            AcpPlanEntry("Run the API tests", "pending"),
        ),
        next = 6,
    )

    private val modes = AcpModes("default", listOf(AcpMode("default", "Default"), AcpMode("plan", "Plan"), AcpMode("acceptEdits", "Accept edits")))

    @Test
    fun empty() = snap("external-empty", variants = two + Variant.Font200) {
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Ready, modes = modes), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun working() = snap("external-working", heightDp = 1200) {
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Working(0), transcript = transcript, modes = modes), emptyMap(), null, ExternalChatActions())
    }

    /** A turn running with nothing moving in it yet: the working line under the user's message. */
    @Test
    fun thinking() = snap("external-thinking", variants = two) {
        val t = ExternalTranscript(items = transcript.items.take(1), next = 1)
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Working(0), transcript = t, modes = modes), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun permission() = snap("external-permission", heightDp = 1200, variants = two + Variant.Font200) {
        val ask = AcpToolCall("t6", "rm -rf node_modules && npm install", AcpToolKind.EXECUTE, AcpToolStatus.PENDING, input = "rm -rf node_modules && npm install")
        val options = listOf(
            AcpPermissionOption("allow", "Allow", AcpOptionKind.ALLOW_ONCE),
            AcpPermissionOption("always", "Always allow", AcpOptionKind.ALLOW_ALWAYS),
            AcpPermissionOption("reject", "Reject", AcpOptionKind.REJECT_ONCE),
        )
        val t = transcript.copy(items = transcript.items.dropLast(1) + ExternalItem.Tool("c6", ask))
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Working(0), transcript = t, permissions = listOf(ExternalPermission(1, ask, options))), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun locusAsks() = snap("external-permission-locus", heightDp = 1100, variants = two) {
        val path = "/workspace/projects/garden-app/.claude/settings.json"
        val ask = AcpToolCall("locus-write-1", path, AcpToolKind.EDIT, AcpToolStatus.PENDING, listOf(AcpToolContent.Diff(path, null, "{\n  \"permissions\": { \"allow\": [\"Bash(npm test)\"] }\n}\n")), listOf(path))
        val options = listOf(
            AcpPermissionOption(ExternalAgentSession.ALLOW, ExternalAgentSession.ALLOW, AcpOptionKind.ALLOW_ONCE),
            AcpPermissionOption(ExternalAgentSession.REJECT, ExternalAgentSession.REJECT, AcpOptionKind.REJECT_ONCE),
        )
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Working(0), transcript = transcript, permissions = listOf(ExternalPermission(1, ask, options, fromLocus = true))), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun finished() = snap("external-finished", heightDp = 1500, variants = two) {
        val done = transcript.copy(
            items = transcript.items.dropLast(1) + listOf(
                ExternalItem.Tool("c5", test.copy(status = AcpToolStatus.COMPLETED, content = listOf(AcpToolContent.Text(" ✓ src/api/health.test.ts (2 tests) 41ms\n Test Files  1 passed (1)\n      Tests  2 passed (2)")))),
                ExternalItem.Agent("a6", "Done: the app runs on Hono and `npm test` passes. The other 13 routes still use Express handlers; say if you want those ported too."),
            ),
            plan = null,
        )
        val change = TrackedChange(1, "u0", "projects/garden-app/src/api/app.ts", TrackedChange.Kind.MODIFIED, 3, 3, "@@ -1,6 +1,6 @@\n-import express from \"express\"\n+import { Hono } from \"hono\"\n", binary = false, isDirectory = false, undone = false, canUndo = true)
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = done, modes = modes), mapOf("u0" to listOf(change)), null, ExternalChatActions())
    }

    @Test
    fun connecting() = snap("external-connecting", variants = two) {
        ExternalChatScreen(mac, true, ExternalChatState(phase = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.STARTING), queued = "Why is the build slow?"), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun signIn() = snap("external-sign-in", variants = two + Variant.Font200) {
        val methods = listOf(AcpAuthMethod("chatgpt", "Sign in with ChatGPT"), AcpAuthMethod("api-key", "Use OPENAI_API_KEY"))
        val custom = dev.locus.core.data.acp.ExternalAgentSpec.custom(dev.locus.core.model.CustomAgent("custom-1", "Goose", "goose acp"))
        ExternalChatScreen(phone.copy(spec = custom), true, ExternalChatState(phase = ExternalPhase.SignIn(methods, null)), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun signInTerminal() = snap("external-sign-in-terminal", variants = two) {
        val opencode = AgentCatalog.builtIn.first { it.id == "opencode" }
        ExternalChatScreen(phone.copy(spec = opencode), true, ExternalChatState(phase = ExternalPhase.SignIn(emptyList(), opencode.signIn)), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun signInMachine() = snap("external-sign-in-machine", variants = two) {
        ExternalChatScreen(mac.copy(spec = claude), true, ExternalChatState(phase = ExternalPhase.SignIn(emptyList(), null)), emptyMap(), null, ExternalChatActions(), signInSheet = false)
    }

    @Test
    fun badSystemCall() = snap("external-bad-system-call", variants = two + Variant.Font200) {
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.BadSystemCall("Bad system call (core dumped)"))), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun notInstalledPhone() = snap("external-not-installed-phone", variants = two) {
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.NotInstalled(null))), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun notInstalledMachine() = snap("external-not-installed-machine", variants = two) {
        ExternalChatScreen(mac, true, ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.NotInstalled(null))), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun dropped() = snap("external-ssh-dropped", heightDp = 1100, variants = two) {
        val t = ExternalTranscript(
            listOf(
                ExternalItem.User("u0", "Why is the build slow?", 0),
                ExternalItem.Agent("a1", "Gradle's configuration cache is off, so every build configures all 31 modules again."),
                ExternalItem.Notice("n2", ExternalItem.Notice.Kind.ENDED, "connection reset"),
            ),
            next = 3,
        )
        ExternalChatScreen(mac, true, ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.SshDropped), transcript = t), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun exited() = snap("external-exited", variants = two) {
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.Exited(1, "Error: Cannot find module '@anthropic-ai/claude-agent-sdk'\n    at Module._resolveFilename (node:internal/modules/cjs/loader:1225:15)"))), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun kiroCrashed() = snap("external-exited-kiro", variants = two + Variant.Font200) {
        val kiro = AgentCatalog.builtIn.first { it.id == "kiro" }
        val stderr = "Warning: Kiro CLI is running as root. Tools and commands can create root-owned files or change permissions. Restart without sudo unless elevated access is intentional.\n" +
            "Hide this warning: kiro-cli settings app.warnOnElevatedPrivileges false\nterminate called after throwing an instance of 'std::system_error'\n  what():  No error information"
        ExternalChatScreen(phone.copy(spec = kiro), true, ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.Exited(1, stderr))), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun agentError() = snap("external-agent-error", heightDp = 1100, variants = two + Variant.Font200) {
        val kiro = AgentCatalog.builtIn.first { it.id == "kiro" }
        val raw = "Your User ID is temporarily suspended. We detected unusual user activity and locked it as a security precaution. " +
            "To restore access, please contact our support team to verify your identity: https://support.aws.amazon.com/#/contacts/kiro (Request ID: 00000000-0000-4000-8000-000000000000)"
        val message = dev.locus.core.data.acp.ExternalFailure.readable(raw)
        val transcript = dev.locus.core.data.acp.ExternalTranscript().user("Add a dark mode toggle", 0L).notice(dev.locus.core.data.acp.ExternalItem.Notice.Kind.FAILED, message)
        ExternalChatScreen(
            phone.copy(spec = kiro), true,
            ExternalChatState(phase = ExternalPhase.Ready, transcript = transcript, failed = dev.locus.core.data.acp.ExternalFailure(message, "Add a dark mode toggle")),
            emptyMap(), null, ExternalChatActions(),
        )
    }

    @Test
    fun gone() = snap("external-gone", variants = two) {
        ExternalChatScreen(null, false, ExternalChatState(), emptyMap(), null, ExternalChatActions())
    }
}
