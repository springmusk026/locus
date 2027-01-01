package dev.locus.feature.chat.agents

import android.app.Activity
import android.content.ContextWrapper
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.locus.core.data.acp.AcpCommand
import dev.locus.core.data.acp.AcpLocation
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalUnsent
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.SavedPrompt
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.Variant
import dev.locus.feature.chat.ChatScreen
import dev.locus.feature.chat.ComposerPrompts
import dev.locus.feature.chat.Fx
import dev.locus.feature.chat.transcriptItems
import org.junit.Test

/**
 * The agent chat in the normal chat's frame (docs/design/unified-agent-chats.md, "One frame"): a long reply with
 * headings, lists, code, a table and links as it streams; narration and long commands in the steps; the keyboard up;
 * and the two chats side by side with the same reply.
 */
class AgentReplyScreenshots : ScreenshotTest() {
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val phone = ExternalChatHeader("Why is the nightly build slow and flaky on CI?", claude, ExternalWhere.Phone("projects/garden-app"), projectId = "p1", projectName = "garden-app")

    private val reply = """
        ## What's slow

        The build spends most of its time in two places:

        1. **Dependency resolution**: nothing is cached between runs, so every job downloads ~400 MB.
        2. **Tests run twice**: `npm test` runs in `check` and again in `ci:all`.

        ### The fix

        ```yaml
        - uses: actions/cache@v4
          with:
            path: ~/.npm
            key: npm-${'$'}{{ hashFiles('package-lock.json') }}
        ```

        | Step | Before | After |
        |---|---|---|
        | Install | 3m 40s | 22s |
        | Tests | 2 × 4m | 4m |

        - See [the workflow](.github/workflows/nightly.yml:12) and [`vite.config.ts`](./vite.config.ts#L8).
        - Caching is described in [GitHub's docs](https://docs.github.com/actions/using-workflows/caching-dependencies-to-speed-up-workflows).
    """.trimIndent()

    private val user = "Why is the nightly build slow? It takes 14 minutes and flakes on `__init__` imports"

    private fun transcript(withReply: Boolean) = ExternalTranscript(
        items = listOfNotNull(
            ExternalItem.User("u0", user, 0),
            ExternalItem.Agent("a1", "Let me look at `__init__.py` and the **kwargs** handling first."),
            ExternalItem.Tool("c2", AcpToolCall("t2", "Read .github/workflows/nightly.yml", AcpToolKind.READ, AcpToolStatus.COMPLETED)),
            ExternalItem.Agent("a3", reply).takeIf { withReply },
        ),
        next = 4,
    )

    /** The long reply as it streams in, at every width, theme and the large font. */
    @Test
    fun longReply() = snap("agent-long-reply", heightDp = 2000) {
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = transcript(true)), emptyMap(), null, ExternalChatActions())
    }

    /**
     * A table wider than the reply in Locus's own chat, saved and streaming: the cut column fades at the edge, as it does
     * in an agent's reply (both draw tables with [dev.locus.feature.chat.ChatTable]).
     */
    @Test
    fun chatTable() = snap("chat-table", heightDp = 320) {
        val table = "| Step | Before | After |\n|---|---|---|\n| Install | 3m 40s | 22s |\n| Tests | 2 × 4m | 4m |"
        androidx.compose.foundation.layout.Column(
            androidx.compose.ui.Modifier.padding(dev.locus.core.designsystem.Spacing.lg),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(dev.locus.core.designsystem.Spacing.lg),
        ) {
            dev.locus.feature.chat.AssistantMarkdown(table)
            dev.locus.feature.chat.StreamingAssistantMarkdown(table)
        }
    }

    /** What a cell holds shows whole: a sentence wraps, and a wide formula's column is as wide as it is (#914). */
    @Test
    fun chatTableCells() = snap("chat-table-cells", heightDp = 700) {
        val root = "\\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a}"
        androidx.compose.foundation.layout.Column(
            androidx.compose.ui.Modifier.padding(dev.locus.core.designsystem.Spacing.lg),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(dev.locus.core.designsystem.Spacing.lg),
        ) {
            dev.locus.feature.chat.AssistantMarkdown("| Step | Why it's slow |\n|---|---|\n| Install | It downloads every dependency again on each run |\n| Tests | They run twice: in `check` and in `ci:all` |")
            dev.locus.feature.chat.AssistantMarkdown("| Case | Roots | Note |\n|---|---|---|\n| Two | \$x = $root\$ | real |\n| One | \$x\$ | double |")
        }
    }

    /** Narration as Markdown, long command titles over two lines with code as code, paths cut in the middle, a long permission. */
    @Test
    fun narrationAndTitles() = snap("agent-narration-titles", heightDp = 1500) {
        val long = AcpToolCall(
            "t4", "Run `npx vitest run --reporter=verbose --coverage src/api/routes/payments/refunds.test.ts src/api/routes/payments/charges.test.ts`",
            AcpToolKind.EXECUTE, AcpToolStatus.COMPLETED,
        )
        val path = AcpToolCall(
            "t5", "Read file", AcpToolKind.READ, AcpToolStatus.COMPLETED,
            locations = listOf(AcpLocation("/workspace/projects/garden-app/src/features/payments/refunds/components/RefundSummaryCard.tsx", 128)),
        )
        val ask = AcpToolCall(
            "t6", "`rm -rf node_modules/.cache && npm ci --prefer-offline --no-audit --no-fund && npm run build -- --mode production`",
            AcpToolKind.EXECUTE, AcpToolStatus.PENDING,
        )
        val t = ExternalTranscript(
            items = listOf(
                ExternalItem.User("u0", user, 0),
                ExternalItem.Agent("a1", "Checking `__init__.py`: the **kwargs** are passed through `_load_config` before the env is read."),
                ExternalItem.Tool("c2", long),
                ExternalItem.Tool("c3", path),
                ExternalItem.Agent("a4", "Two `.test.ts` files import the *same* fixture; that's the flake."),
            ),
            next = 5,
        )
        val options = listOf(
            AcpPermissionOption("allow", "Allow once", AcpOptionKind.ALLOW_ONCE),
            AcpPermissionOption("reject", "Reject", AcpOptionKind.REJECT_ONCE),
        )
        ExternalChatScreen(
            phone, true,
            ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = t, permissions = listOf(ExternalPermission(1, ask, options))),
            emptyMap(), null, ExternalChatActions(),
        )
    }

    /** A message that didn't reach the agent: marked on its bubble, Send and Discard in the dock. */
    @Test
    fun unsent() = snap("agent-unsent", variants = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)) {
        val t = ExternalTranscript().user("Fix the flaky test", 0)
        ExternalChatState(phase = ExternalPhase.Ready, transcript = t, unsent = ExternalUnsent(listOf("u0"), "Fix the flaky test"))
            .let { ExternalChatScreen(phone, true, it, emptyMap(), null, ExternalChatActions()) }
    }

    /** Files waiting to go (any kind, in the normal chat's chips), and the note on the ones that couldn't. */
    @Test
    fun attachments() = snap("agent-attachments", variants = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)) {
        val pdf = Part.Attachment("spec.pdf", "application/pdf", "/data/inbox/spec.pdf", "inbox/spec.pdf", 482_000)
        val log = Part.Attachment("build.log", "text/plain", "/data/inbox/build.log", "inbox/build.log", 12_400)
        val notice = AttachNotice(listOf("deploy.pem" to dev.locus.core.data.acp.AttachRefusal.SECRET, "screen-recording.mp4" to dev.locus.core.data.acp.AttachRefusal.TOO_BIG, "notes.md" to dev.locus.core.data.acp.AttachRefusal.KEYS_CLOSED))
        ExternalChatScreen(
            phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = ExternalTranscript().user(user, 0)), emptyMap(), null,
            ExternalChatActions(), attachments = listOf(pdf, log), attachNotice = notice, initialText = "Why does this fail?",
        )
    }

    /** A long upload: the file on its way with Stop above the empty box, and a note about ones that couldn't go. */
    @Test
    fun sendingFile() = snap("agent-sending-file", variants = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)) {
        val notice = AttachNotice(listOf("raw-footage.mov" to dev.locus.core.data.acp.AttachRefusal.TOO_BIG, "dataset.csv" to dev.locus.core.data.acp.AttachRefusal.NO_SPACE))
        ExternalChatScreen(
            phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = ExternalTranscript().user(user, 0)), emptyMap(), null,
            ExternalChatActions(), attachNotice = notice, sendingFile = "selforder-restaurant-screen-recording-2026-12-26.mp4",
        )
    }

    /** The + sheet: photos, the camera, any file and the saved prompts, for every agent. */
    @Test
    fun attachSheet() = snap("agent-attach-sheet", variants = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)) {
        ExternalMoreSheet(options = emptyList(), pictures = true, onAttach = {}, onOption = {}, onToggle = { _, _ -> }, onDismiss = {}, onPrompts = {}, auto = { dev.locus.feature.chat.AutoRow(on = true) {} })
    }

    @Composable
    private fun Slash(text: String, prompts: List<SavedPrompt>, commands: List<AcpCommand>) = ExternalChatScreen(
        phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = ExternalTranscript().user(user, 0), commands = commands), emptyMap(), null,
        ExternalChatActions(), initialText = text, prompts = ComposerPrompts(prompts, pick = { _, _, _ -> }, open = {}, insertion = null, consumed = {}),
    )

    private val commands = listOf(AcpCommand("review", "Review the uncommitted changes"), AcpCommand("security-review", "Look for security problems"))
    private val prompts = listOf(
        SavedPrompt("a", "Review notes", "Tidy these review notes into {{field:Format|a list}}:\n{{clipboard}}"),
        SavedPrompt("b", "Release text", "Write the release text for {{date}}."),
    )

    /** `/re`: the agent's commands, then the saved prompts under their heading. */
    @Test
    fun slashPrompts() = snap("agent-slash-prompts", variants = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)) { Slash("/re", prompts, commands) }

    /** A bare `/`, no prompts saved, an agent without commands: Locus's own, then the way to make a prompt. */
    @Test
    fun slashNoPrompts() = snap("agent-slash-no-prompts", variants = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)) { Slash("/", emptyList(), emptyList()) }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun slashPromptsArabic() = snap("agent-slash-prompts-ar", variants = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)) {
        Slash("/re", listOf(SavedPrompt("a", "Review ملاحظات", "رتّب هذه الملاحظات في قائمة:\n{{clipboard}}")), commands)
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun attachSheetArabic() = snap("agent-attach-sheet-ar", variants = listOf(Variant.Light360)) {
        ExternalMoreSheet(options = emptyList(), pictures = true, onAttach = {}, onOption = {}, onToggle = { _, _ -> }, onDismiss = {}, onPrompts = {}, auto = { dev.locus.feature.chat.AutoRow(on = true) {} })
    }

    /** The keyboard up: the composer above it, the dock's cards capped so the reply still shows. */
    @Test
    fun keyboardOpen() = snap("agent-keyboard", steps = listOf(keyboard), variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)) {
        host = LocalView.current
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = transcript(true)), emptyMap(), null, ExternalChatActions())
    }

    /** The same reply in a Locus chat (top) and an agent chat (bottom), the keyboard up: one frame, one look. */
    @Test
    fun parityKeyboard() = snap("agent-parity-keyboard", heightDp = 1600, steps = listOf(keyboard), variants = listOf(Variant.Light360, Variant.Dark360)) {
        host = LocalView.current
        Column {
            Box(Modifier.fillMaxWidth().height(800.dp)) { LocusChat() }
            Box(Modifier.fillMaxWidth().height(800.dp)) {
                ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = transcript(true)), emptyMap(), null, ExternalChatActions())
            }
        }
    }

    @Composable
    private fun LocusChat() {
        fun msg(id: String, role: Role, vararg parts: Part) = Message(id, "c", role, parts.toList(), 0)
        val messages = listOf(
            msg("u1", Role.USER, Part.Text(user)),
            msg("a1", Role.ASSISTANT, Part.Text("Let me look at `__init__.py` and the **kwargs** handling first."), Fx.call("r1", "read_file", "path" to ".github/workflows/nightly.yml")),
            msg("r1", Role.TOOL, Fx.result("r1", "read_file", "name: nightly")),
            msg("a2", Role.ASSISTANT, Part.Text(reply)),
        )
        ChatScreen(
            state = Fx.state(transcriptItems(messages), title = "Why is the nightly build slow and flaky on CI?"),
            onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
        )
    }

    private var host: View? = null

    /** The keyboard comes up (300 dp over a 24 dp navigation bar), as the window tells an edge-to-edge app. */
    private val keyboard = Step.Act {
        val view = host!!
        var c = view.context
        while (c is ContextWrapper && c !is Activity) c = c.baseContext
        (c as? Activity)?.let { WindowCompat.setDecorFitsSystemWindows(it.window, false) }
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 24))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 300))
            .setVisible(WindowInsetsCompat.Type.ime(), true)
            .build()
        ViewCompat.dispatchApplyWindowInsets(view, insets)
    }
}
