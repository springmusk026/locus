package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import dev.locus.core.data.acp.AcpAuthMethod
import dev.locus.core.data.acp.AcpCommand
import dev.locus.core.data.acp.AcpConfigChoice
import dev.locus.core.data.acp.AcpConfigOption
import dev.locus.core.data.acp.AcpLocation
import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.ExternalFile
import dev.locus.core.data.acp.ExternalFileView
import dev.locus.core.data.acp.ExternalTerminalView
import dev.locus.core.data.acp.ExternalUsage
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
import dev.locus.core.screenshot.Step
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

    private val read = AcpToolCall("t1", "Read src/api/app.ts", AcpToolKind.READ, AcpToolStatus.COMPLETED, locations = listOf(AcpLocation("/workspace/projects/garden-app/src/api/app.ts", 12)))
    private val edit = AcpToolCall(
        "t2", "Edit src/api/app.ts", AcpToolKind.EDIT, AcpToolStatus.COMPLETED,
        content = listOf(AcpToolContent.Diff("/workspace/projects/garden-app/src/api/app.ts", before, after)),
        locations = listOf(AcpLocation("/workspace/projects/garden-app/src/api/app.ts", 12)),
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
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = transcript, modes = modes), emptyMap(), null, ExternalChatActions())
    }

    /** A turn running with nothing moving in it yet: the working line under the user's message. */
    @Test
    fun thinking() = snap("external-thinking", variants = two) {
        val t = ExternalTranscript(items = transcript.items.take(1), next = 1)
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = t, modes = modes), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun permission() = snap("external-permission", heightDp = 1200, variants = two + Variant.Font200) {
        Asks()
    }

    /** In a window of 520dp (half a screen) the answers stay in reach. The step gives the card the time to take its form for the height. */
    @Test
    fun permissionShort() = snapAfter("external-permission-short", listOf(Step.Act {}), heightDp = 520, variants = two + Variant.Font200) { Asks() }

    @Composable
    private fun Asks() {
        val ask = AcpToolCall("t6", "rm -rf node_modules && npm install", AcpToolKind.EXECUTE, AcpToolStatus.PENDING, input = """{"command":"rm -rf node_modules && npm install","description":"Install the packages afresh","cwd":"/workspace/shop","run_in_background":true,"env":{}}""")
        val options = listOf(
            AcpPermissionOption("allow", "Allow", AcpOptionKind.ALLOW_ONCE),
            AcpPermissionOption("always", "Always allow", AcpOptionKind.ALLOW_ALWAYS),
            AcpPermissionOption("reject", "Reject", AcpOptionKind.REJECT_ONCE),
        )
        val t = transcript.copy(items = transcript.items.dropLast(1) + ExternalItem.Tool("c6", ask))
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = t, permissions = listOf(ExternalPermission(1, ask, options))), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun locusAsks() = snap("external-permission-locus", heightDp = 1100, variants = two) {
        val path = "/workspace/projects/garden-app/.claude/settings.json"
        val ask = AcpToolCall("locus-write-1", path, AcpToolKind.EDIT, AcpToolStatus.PENDING, listOf(AcpToolContent.Diff(path, null, "{\n  \"permissions\": { \"allow\": [\"Bash(npm test)\"] }\n}\n")), listOf(AcpLocation(path)))
        val options = listOf(
            AcpPermissionOption(ExternalAgentSession.ALLOW, ExternalAgentSession.ALLOW, AcpOptionKind.ALLOW_ONCE),
            AcpPermissionOption(ExternalAgentSession.REJECT, ExternalAgentSession.REJECT, AcpOptionKind.REJECT_ONCE),
        )
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = transcript, permissions = listOf(ExternalPermission(1, ask, options, fromLocus = true))), emptyMap(), null, ExternalChatActions())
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

    /** Each turn's receipt line (docs/design/external-agents.md, "After a turn"): a stopped turn, then a finished one with its files and cost. */
    @Test
    fun receipts() = snap("external-receipts", heightDp = 1500, variants = two + Variant.Font200) {
        val turns = ExternalTranscript(
            items = listOf(
                ExternalItem.User("u0", "Port every route to Hono", 0),
                ExternalItem.Tool("c1", read),
                ExternalItem.Notice("n2", ExternalItem.Notice.Kind.STOPPED),
                ExternalItem.User("u3", "Just /health for now, keep the tests green", 0),
                ExternalItem.Tool("c4", edit),
                ExternalItem.Agent("a5", "Done: /health runs on Hono and `npm test` passes."),
            ),
            next = 6,
        )
        val change = TrackedChange(1, "u3", "projects/garden-app/src/api/app.ts", TrackedChange.Kind.MODIFIED, 3, 3, "", binary = false, isDirectory = false, undone = false, canUndo = true)
        val receipts = mapOf(
            "u0" to dev.locus.core.data.acp.AgentTurnRecord("r0", "u0", 0, 12_000, dev.locus.core.model.TaskOutcome.STOPPED, null, null, null),
            "u3" to dev.locus.core.data.acp.AgentTurnRecord("r1", "u3", 0, 252_000, dev.locus.core.model.TaskOutcome.DONE, null, 0.04, "USD"),
        )
        ExternalChatScreen(
            phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = turns, modes = modes), mapOf("u3" to listOf(change)), null, ExternalChatActions(),
            receipts = receipts,
        )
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

    /** ssh_exec set to Deny: the command alone, nothing Locus would run there. */
    @Test
    fun notInstalledDenied() = snap("external-not-installed-machine-denied", variants = two) {
        ExternalChatScreen(mac.copy(machineCommands = false), true, ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.NotInstalled(null))), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun machineRemoved() = snap("external-machine-removed", variants = two + Variant.Font200) {
        val gone = mac.copy(where = ExternalWhere.Ssh("h1", "", "/Users/sam/garden-app"))
        ExternalChatScreen(gone, true, ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.SshFailed("No such machine.", refused = true))), emptyMap(), null, ExternalChatActions())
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

    private val codexPhone = phone.copy(spec = dev.locus.core.data.acp.AgentCatalog.builtIn.first { it.id == "codex-acp" })

    /** An older Codex on the phone (#880): the update offered, and why the command under it didn't run. */
    @Test
    fun codexOutdated() = snap("external-codex-outdated", heightDp = 1000, variants = two + Variant.Font200) {
        val pwd = AcpToolCall("t1", "pwd", AcpToolKind.EXECUTE, AcpToolStatus.FAILED, listOf(AcpToolContent.Text("error building bubblewrap command: cannot establish app-server socket mount isolation")))
        val t = ExternalTranscript(items = listOf(ExternalItem.User("u0", "Where are you?", 0), ExternalItem.Tool("c1", pwd), ExternalItem.Agent("a2", "The shell failed to start.")), next = 3)
        ExternalChatScreen(codexPhone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = t, modeTrouble = dev.locus.core.data.acp.ModeTrouble.OUTDATED), emptyMap(), null, ExternalChatActions())
    }

    /** Codex's modes on the phone: the two that work, and what protects the user in them. */
    @Test
    fun codexModes() = snap("external-codex-modes", variants = two + Variant.Font200) {
        val mode = AcpConfigOption(
            "mode", "Mode", "Approval and sandboxing preset for the session", AcpConfigOption.MODE, current = "external-sandbox",
            choices = listOf(
                AcpConfigChoice("agent-full-access", "Full access", "Unrestricted access to the internet and any file on your computer"),
                AcpConfigChoice("external-sandbox", "Host sandbox", "Ask before untrusted commands and file changes in the host's sandbox."),
            ),
        )
        OptionSheet(mode, onPick = {}, onDismiss = {}, note = modesNote(codexPhone, ExternalChatState(options = listOf(mode)), mode))
    }

    // Claude's options as it advertised them on the phone (core/data test resources acp/claude.json), trimmed.
    private val options = listOf(
        AcpConfigOption("mode", "Mode", category = AcpConfigOption.MODE, current = "default", choices = listOf(AcpConfigChoice("default", "Default"), AcpConfigChoice("plan", "Plan"), AcpConfigChoice("acceptEdits", "Accept edits"))),
        AcpConfigOption("model", "Model", category = AcpConfigOption.MODEL, current = "sonnet", choices = listOf(AcpConfigChoice("default", "Default (recommended)"), AcpConfigChoice("sonnet", "Sonnet"), AcpConfigChoice("haiku", "Haiku"))),
        AcpConfigOption("effort", "Effort", category = AcpConfigOption.THOUGHT_LEVEL, current = "high", choices = listOf(AcpConfigChoice("low", "Low"), AcpConfigChoice("medium", "Medium"), AcpConfigChoice("high", "High"))),
        AcpConfigOption("fast", "Fast mode", boolean = true, current = "true"),
    )

    private val usage = ExternalUsage(used = 53_000, size = 200_000, cost = 0.42, currency = "USD")

    /** The same turn as Locus's own chat shows one: steps card, live terminal with Stop, plan dock, options in the bar, context meter. */
    @Test
    fun parityWorking() = snap("external-parity-working", heightDp = 1300, variants = two + Variant.Font200) {
        val npm = test.copy(content = listOf(AcpToolContent.Terminal("locus-term-1")))
        val t = transcript.copy(items = transcript.items.dropLast(1) + ExternalItem.Tool("c5", npm), usage = usage)
        val live = ExternalTerminalView("locus-term-1", "npm test -- --run src/api", " RUN  v2.1.8 /workspace/projects/garden-app\n ✓ src/api/health.test.ts (2 tests) 41ms\n", truncated = false, exit = null)
        ExternalChatScreen(
            phone, true,
            ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = t, options = options, terminals = mapOf(live.id to live)),
            emptyMap(), null, ExternalChatActions(),
        )
    }

    /** The finished turn in the normal chat's shapes: reply with copy and read aloud, changes card, the terminal's end kept. */
    @Test
    fun parityFinished() = snap("external-parity-finished", heightDp = 1500, variants = two + Variant.Font200) {
        val npm = test.copy(status = AcpToolStatus.COMPLETED, content = listOf(AcpToolContent.Terminal("locus-term-1", " ✓ src/api/health.test.ts (2 tests) 41ms\n Tests  2 passed (2)\n", exitCode = 0)))
        val t = transcript.copy(
            items = transcript.items.dropLast(1) + listOf(
                ExternalItem.Tool("c5", npm),
                ExternalItem.Agent("a6", "Done: the app runs on Hono and `npm test` passes."),
            ),
            plan = null,
            usage = usage,
        )
        val change = TrackedChange(1, "u0", "projects/garden-app/src/api/app.ts", TrackedChange.Kind.MODIFIED, 3, 3, "@@ -1,6 +1,6 @@\n-import express from \"express\"\n+import { Hono } from \"hono\"\n", binary = false, isDirectory = false, undone = false, canUndo = true)
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = t, options = options), mapOf("u0" to listOf(change)), null, ExternalChatActions())
    }

    /** A reply with a picture the agent sent and files it named: cards that open, and a clear state for one that isn't there. */
    @Test
    fun replyFiles() = snap("external-reply-files", heightDp = 1500, variants = two + Variant.Font200) {
        val dir = java.nio.file.Files.createTempDirectory("external-files").toFile()
        val png = java.io.File(dir, "red-panda-dev.png").also { f ->
            val img = java.awt.image.BufferedImage(320, 200, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            g.color = java.awt.Color(0xC8, 0x5A, 0x2E)
            g.fillRect(0, 0, 320, 200)
            g.color = java.awt.Color(0x3A, 0x2A, 0x20)
            g.fillOval(110, 50, 100, 100)
            g.dispose()
            javax.imageio.ImageIO.write(img, "png", f)
        }
        val report = java.io.File(dir, "report.md").apply { writeText("# Report\n") }
        val sent = ExternalFile("red-panda-dev.png", "image/png", "inbox/agents/c1/red-panda-dev.png", stored = true, size = png.length())
        val text = "Here's red-panda-dev.png:\n\n![red panda](/root/.gemini/antigravity-cli/brain/1f2e/panda-sketch.png)\n\nThe notes are in [report.md](/workspace/projects/garden-app/report.md), and the old draft was [draft.md](/root/draft.md)."
        val t = ExternalTranscript(
            listOf(
                ExternalItem.User("u0", "Draw a red panda for the dev page and write up what you did", 0),
                ExternalItem.Agent("a1", text, files = listOf(sent)),
            ),
            next = 2,
        )
        val files = mapOf(
            fileKey(sent) to ExternalFileView.Ready(sent.name, png.length(), png.path, "image/png", sent.path),
            "agent:/root/.gemini/antigravity-cli/brain/1f2e/panda-sketch.png" to ExternalFileView.Ready("panda-sketch.png", png.length() + 1, png.path, "image/png", "inbox/agents/c1/linux/1/panda-sketch.png"),
            "agent:/workspace/projects/garden-app/report.md" to ExternalFileView.Ready("report.md", report.length(), report.path, "text/markdown", "projects/garden-app/report.md"),
            "agent:/root/draft.md" to ExternalFileView.Missing("draft.md", "/root/draft.md"),
        )
        ExternalChatScreen(phone.copy(spec = AgentCatalog.builtIn.first { it.id == "antigravity-acp" }), true, ExternalChatState(phase = ExternalPhase.Ready, transcript = t), emptyMap(), null, ExternalChatActions(), files = files)
    }

    /** The agent's `/` commands over the box, with what to type after them. */
    @Test
    fun slashCommands() = snap("external-slash", variants = two + Variant.Font200) {
        val commands = listOf(AcpCommand("init", "Create an AGENTS.md for this project"), AcpCommand("mcp", "List MCP tools", "[reconnect]"), AcpCommand("review", "Review the current changes"))
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Ready, commands = commands, options = options), emptyMap(), null, ExternalChatActions(), initialText = "/")
    }

    @Test
    fun optionSheet() = snap("external-option-sheet", variants = two + Variant.Font200) {
        OptionSheet(options[1].copy(choices = options[1].choices.map { it.copy(description = "For everyday tasks") }), onPick = {}, onDismiss = {})
    }

    @Test
    fun sessions() = snap("external-sessions", variants = two + Variant.Font200) {
        val list = listOf(
            AcpSessionInfo("s1", "/workspace/projects/garden-app", "Port the API routes to Hono", "2026-12-07T10:00:00Z"),
            AcpSessionInfo("s2", "/workspace/projects/garden-app", null, "2026-12-05T16:30:00Z"),
        )
        SessionsSheet("Claude Code", SessionsUi.Loaded(list, next = "p2"), onOpen = {}, onMore = {}, onRetry = {}, onDismiss = {})
    }

    @Test
    fun sessionsEmpty() = snap("external-sessions-empty", variants = two) {
        SessionsSheet("Claude Code", SessionsUi.Loaded(emptyList(), next = null), onOpen = {}, onMore = {}, onRetry = {}, onDismiss = {})
    }

    @Test
    fun sessionsFailed() = snap("external-sessions-failed", variants = two) {
        SessionsSheet("Claude Code", SessionsUi.Failed("Method not found: session/list"), onOpen = {}, onMore = {}, onRetry = {}, onDismiss = {})
    }

    @Test
    fun usageSheet() = snap("external-usage", variants = two + Variant.Font200) {
        UsageSheet("Claude Code", usage, onDismiss = {})
    }

    private fun oldAgent(version: String) = ExternalChatState(
        phase = ExternalPhase.Ready, modes = modes,
        agent = dev.locus.core.data.acp.AcpAgentInfo(1, "claude", null, version, loadSession = true, promptImage = false, authMethods = emptyList(), systemPrompt = true),
    )

    @Test
    fun oldVersion() = snap("external-old-version", variants = two + Variant.Font200) {
        ExternalChatScreen(phone, true, oldAgent("0.117.1"), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun oldVersionMachine() = snap("external-old-version-machine", variants = two) {
        ExternalChatScreen(mac.copy(spec = claude), true, oldAgent("0.117.1"), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun oldVersionDenied() = snap("external-old-version-denied", variants = two) {
        ExternalChatScreen(mac.copy(spec = claude, machineCommands = false), true, oldAgent("0.117.1"), emptyMap(), null, ExternalChatActions())
    }

    /** Since the day itself, whatever day the test runs. */
    @Test
    fun oldVersionSince() = snap("external-old-version-since", heightDp = 400, variants = two) {
        androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
            OldVersionBanner(claude, "0.117.1", claude.oldest!!, onUpdate = {}, today = java.time.LocalDate.of(2027, 2, 16))
        }
    }

    private val told = dev.locus.core.data.acp.AgentBrief(
        dev.locus.core.data.acp.AgentBriefs.ON_PHONE + "\n\n" + dev.locus.core.data.acp.AgentBriefs.HEADING + "\n\nUse Hono, not Express. Keep the tests green.",
        "garden-app", dev.locus.core.data.acp.AgentBrief.Instructions.SENT,
    )

    @Test
    fun brief() = snap("external-brief", heightDp = 1100, variants = two + Variant.Font200) { AgentBriefSheet("Claude", told, false, BriefActions()) {} }

    @Test
    fun briefTrouble() = snap("external-brief-trouble", heightDp = 1100, variants = two) {
        AgentBriefSheet("Claude", told.copy(text = dev.locus.core.data.acp.AgentBriefs.ON_MACHINE, instructions = dev.locus.core.data.acp.AgentBrief.Instructions.UNCHECKED), true, BriefActions()) {}
    }

    @Test
    fun briefEmpty() = snap("external-brief-no-instructions", variants = two) {
        AgentBriefSheet("Claude", dev.locus.core.data.acp.AgentBrief(dev.locus.core.data.acp.AgentBriefs.ON_PHONE, "garden-app"), false, BriefActions()) {}
    }

    @Test
    fun briefReading() = snap("external-brief-reading", heightDp = 500, variants = two) { AgentBriefSheet("Claude", null, false, BriefActions()) {} }
}
