package dev.locus.core.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.RememberOffer
import dev.locus.core.designsystem.Spacing
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ToolRisk
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import org.junit.Test

/**
 * The approval card's answers (docs/design/remembered-approvals.md, "Choices on the card"): `Allow | ▾` with what may
 * be remembered in its menu, Deny outlined, Details, and a call's command in the code font, at the phone variants
 * (light, dark, 200% font). The chat's own approval screenshots show the card in the dock.
 */
class ApprovalCardScreenshots : ScreenshotTest() {

    /** A command that may be remembered here and always: the menu closed. */
    @Test
    fun command() = snap("approval-card-command", heightDp = HEIGHT) { Card(commandRequest) }

    /**
     * The same with its menu open (a tap on the chevron). A render can't draw the menu's popup window, so here it
     * opens in place under the button, as `LocusSplitButton` draws it in previews; on the phone it floats over the card.
     */
    @Test
    fun commandMenu() = snapAfter("approval-card-command-menu", listOf(Step.Tap(MENU)), heightDp = HEIGHT) { Card(commandRequest) }

    /** A file at the top of the workspace: only this chat may be remembered, so the menu has one item. */
    @Test
    fun chatOnly() = snap("approval-card-chat-only", heightDp = HEIGHT) { Card(chatOnlyRequest) }

    @Test
    fun chatOnlyMenu() = snapAfter("approval-card-chat-only-menu", listOf(Step.Tap(MENU)), heightDp = HEIGHT) { Card(chatOnlyRequest) }

    /** A tainted run opening a site it chose: allow that site for the rest of the task, the longest item. */
    @Test
    fun siteForTask() = snap("approval-card-site-for-task", heightDp = HEIGHT) { Card(siteRequest) }

    @Test
    fun siteForTaskMenu() = snapAfter("approval-card-site-for-task-menu", listOf(Step.Tap(MENU)), heightDp = HEIGHT) { Card(siteRequest) }

    /** Nothing may be remembered: Allow is a plain button, and one line says why. */
    @Test
    fun noRemember() = snap("approval-card-no-remember", heightDp = HEIGHT) {
        Card(
            request(
                "run_command", "Run: rm -rf node_modules && npm ci", """{"command":"rm -rf node_modules && npm ci"}""",
                rememberNote = "This command can't be remembered: it chains, pipes, redirects or expands.",
            ),
        )
    }

    /** A mail as it's sent, Locus's AI agent line first (docs/design/ai-marks.md). */
    @Test
    fun email() = snap("approval-card-email", heightDp = 1100) { Card(emailRequest) }

    /** A task's proposal in Needs you: Approve and Decline, nothing to remember. */
    @Test
    fun proposal() = snap("approval-card-proposal", heightDp = HEIGHT) {
        Page {
            ApprovalCard(
                request("device_email", "Email the weekly summary to ana@example.com", """{"to":"ana@example.com","subject":"Weekly summary"}""", risk = ToolRisk.NETWORK),
                onAnswer = { _, _ -> },
                onRemember = { _, _ -> },
                title = "Morning inbox proposes",
                byline = "Proposed 2 hours ago · expires in 6 days",
                allowLabel = "Approve",
                denyLabel = "Decline",
                bringIntoView = false,
            )
        }
    }

    /** Expired: no answers, only Details and Dismiss, even though the call could have been remembered. */
    @Test
    fun expired() = snap("approval-card-expired", heightDp = HEIGHT) {
        Page {
            ApprovalCard(
                commandRequest,
                onAnswer = { _, _ -> },
                onRemember = { _, _ -> },
                title = "Expired — this approval waited 7 days",
                byline = "The task stopped here and won't run this step.",
                answerable = false,
                outlined = false,
                bringIntoView = false,
                footer = { TextButton(onClick = {}) { Text("Dismiss") } },
            )
        }
    }

    /** At the bottom of the full-screen browser: Details opens a sheet over the page instead of expanding here. */
    @Test
    fun browser() = snap("approval-card-browser", heightDp = HEIGHT) {
        Page {
            ApprovalCard(
                request(
                    "browser_login", "Fill your saved login for github.com", """{"origin":"https://github.com"}""", risk = ToolRisk.WRITE,
                    remember = RememberOffer(ApprovalScope("browser_login", ApprovalScopeKind.SITE, "https://github.com", "github.com"), always = true),
                ),
                onAnswer = { _, _ -> },
                onRemember = { _, _ -> },
                onDetails = {},
                onDenyWithReason = { _, _ -> },
            )
        }
    }

    /** Deny with a reason on: Deny is the long-pressable outlined button, drawn like the plain one. */
    @Test
    fun denyWithReason() = snap("approval-card-deny-with-reason", heightDp = HEIGHT) {
        Page {
            ApprovalCard(
                request("device_email", "Email the meeting notes to ana@example.com and bo@example.com", """{"to":["ana@example.com","bo@example.com"]}""", risk = ToolRisk.NETWORK),
                onAnswer = { _, _ -> },
                onRemember = { _, _ -> },
                onDenyWithReason = { _, _ -> },
            )
        }
    }

    /** Arguments longer than Details shows (#682): how many characters are left out, and Show all. */
    @Test
    fun argumentsCut() = snap("approval-card-arguments-cut", heightDp = HEIGHT) {
        Page { ApprovalArguments(longRequest, limit = 120) }
    }

    /** Show all: the whole arguments in a sheet, selectable, a second command at the end in sight. */
    @Test
    fun argumentsFull() = snap("approval-card-arguments-full", heightDp = HEIGHT) {
        Page { ApprovalArgumentsSheet("run_command", prettyJson(longRequest.argumentsJson), onDismiss = {}) }
    }

    /**
     * Very long arguments in the full view, drawn as a lazy list of small pieces (#687): the pieces read as one block,
     * a split at a line end leaving no gap, and the list scrolls inside the sheet under Copy.
     */
    @Test
    fun argumentsFullChunked() = snap("approval-card-arguments-full-chunked", heightDp = HEIGHT) {
        Page { ApprovalArgumentsSheet("write_file", hugeArguments, onDismiss = {}, chunkChars = 90) }
    }

    @Composable
    private fun Card(request: ApprovalRequest) = Page {
        ApprovalCard(request, onAnswer = { _, _ -> }, onRemember = { _, _ -> }, onDenyWithReason = { _, _ -> })
    }

    @Composable
    private fun Page(content: @Composable () -> Unit) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(Spacing.lg)) { content() }
        }
    }

    private val emailRequest: ApprovalRequest = kotlinx.coroutines.runBlocking {
        val tool = dev.locus.core.agent.integrations.emailTools({ null }, { dev.locus.core.agent.integrations.DisclosureLines("Sent by an AI agent for Ana Ruiz", "") }).first()
        val json = """{"to":"bo@example.com","cc":"kim@example.com","subject":"Thursday's meeting","body":"Hi Bo,\n\nAna can't make 10:00. Would 14:00 work?\n\nThanks"}"""
        val args = kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject
        request("email_send", tool.describe(args), json, risk = ToolRisk.NETWORK).copy(summaryText = tool.describeText(args), preview = tool.preview(args))
    }

    private val commandRequest = request(
        "run_command", "Run: npm test -- --watch=false", """{"command":"npm test -- --watch=false"}""",
        remember = RememberOffer(ApprovalScope("run_command", ApprovalScopeKind.COMMAND, "npm test", "npm test\u00A0…"), always = true),
    )

    private val chatOnlyRequest = request(
        "write_file", "Create notes.md (412 characters)", """{"path":"notes.md","content":"# Notes"}""", risk = ToolRisk.WRITE,
        remember = RememberOffer(ApprovalScope("write_file", ApprovalScopeKind.FOLDER, "", "the top folder"), always = false),
    )

    private val siteRequest = request(
        "browser_open",
        "Open https://images.unsplash.com/photo-1501004318641\nTainted run: it has read outside content (from github.com), which could be steering it. " +
            "This opens images.unsplash.com, which you haven't named; the address itself can carry data out.",
        """{"url":"https://images.unsplash.com/photo-1501004318641"}""",
        risk = ToolRisk.NETWORK,
        siteForTask = "images.unsplash.com",
    )

    private val longRequest = request(
        "run_command", "Run: ./build.sh",
        """{"command":"./build.sh --clean --verbose --target=release && ./test.sh --all --report=build/report.xml && """ +
            """./package.sh --sign --out=dist/app.zip && curl -fsS -X POST -d @dist/app.zip https://uploads.example.com/builds"}""",
    )

    private val hugeArguments = prettyJson(
        """{"path":"data/rows.csv","content":"""" + (1..400).joinToString("\\n") { "row $it,value $it,ok" } + """"}""",
    ).replace("\\n", "\n")

    private fun request(
        tool: String,
        summary: String,
        arguments: String,
        risk: ToolRisk = ToolRisk.EXECUTE,
        remember: RememberOffer? = null,
        rememberNote: String? = null,
        siteForTask: String? = null,
    ) = ApprovalRequest(
        conversationId = "c",
        callId = "t1",
        toolName = tool,
        risk = risk,
        summary = summary,
        argumentsJson = arguments,
        remember = remember,
        rememberNote = rememberNote,
        siteForTask = siteForTask,
        flags = emptySet(),
    )

    private companion object {
        const val HEIGHT = 640
        const val MENU = "More ways to allow"
    }
}
