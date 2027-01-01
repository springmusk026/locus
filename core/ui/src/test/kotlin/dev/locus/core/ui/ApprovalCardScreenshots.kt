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
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.RememberOffer
import dev.locus.core.designsystem.Spacing
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ExactCall
import dev.locus.core.model.ToolRisk
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.Variant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

/**
 * The approval card (docs/design/approvals-waiting.md, "What the card says"): what is asked, how long to allow it, Deny and
 * Allow, Details, for each kind of request. The chat's own approval screenshots show it in the dock.
 */
class ApprovalCardScreenshots : ScreenshotTest() {

    /** A command that may be remembered here and always: Once is chosen. */
    @Test
    fun command() = snap("approval-card-command", heightDp = HEIGHT, variants = Variant.look) { Card(commandRequest) }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun commandArabic() = snap("approval-card-command-arabic", heightDp = HEIGHT, variants = Variant.look) { Card(commandRequest) }

    /** The folder is a value of its own; so are a project and a machine whose names aren't plain. */
    @Test
    fun commandFolder() = snap("approval-card-command-folder", heightDp = LONG + 100, variants = Variant.look) {
        val sent = """{"command":"npm test -- --watch=false","cwd":"packages/web"}"""
        val machine = dev.locus.core.agent.CallMachine.Remote("h", "Pi in the hall", "/srv/app")
        Page {
            ApprovalCard(commandRequest.copy(argumentsJson = sent), { _, _ -> }, { _, _ -> }, index = 0, count = 2)
            ApprovalCard(commandRequest.copy(argumentsJson = sent, place = dev.locus.core.agent.CallPlace("Garden app, new", machine)), { _, _ -> }, { _, _ -> }, index = 1, count = 2)
        }
    }

    /** Always chosen: what it allows and where, before it counts. */
    @Test
    fun commandAlways() = snapAfter("approval-card-command-always", listOf(Step.Tap("Always")), heightDp = HEIGHT, variants = Variant.look - Variant.Font200) { Card(commandRequest) }

    /** At a large font the choice is one row that opens. */
    @Test
    fun commandChoices() = snapAfter("approval-card-command-choices", listOf(Step.Tap("Once")), heightDp = 1000, variants = listOf(Variant.Font200)) { Card(commandRequest) }

    /** Details: the facts in words, then nothing left to show as the tool gave it. */
    @Test
    fun commandDetails() = snapAfter("approval-card-command-details", listOf(Step.Tap("Details")), heightDp = 1000, variants = Variant.look) { Card(commandRequest) }

    /** In the chat's dock, with a script longer than its room: the answers stay, Allow shows the rest first. */
    @Test
    fun pinned() = snap("approval-card-pinned", heightDp = HEIGHT, variants = Variant.look) { Pinned() }

    /** With the keyboard open: what is left of the dock. */
    @Test
    fun pinnedLow() = snap("approval-card-pinned-low", heightDp = 400, variants = Variant.look) { Pinned() }

    /** Several requests in a list are one surface. */
    @Test
    fun joined() = snap("approval-card-joined", heightDp = LONG, variants = Variant.look) {
        Page {
            listOf(commandRequest, siteRequest, emailRequest).forEachIndexed { i, r ->
                ApprovalCard(r, onAnswer = { _, _ -> }, onRemember = { _, _ -> }, index = i, count = 3)
            }
        }
    }

    /** A file at the top of the workspace: only this chat may be remembered, so there is no Always. */
    @Test
    fun chatOnly() = snap("approval-card-chat-only", heightDp = HEIGHT) { Card(chatOnlyRequest) }

    /** A tainted run opening a site it chose: that site for the rest of the task. */
    @Test
    fun siteForTask() = snap("approval-card-site-for-task", heightDp = HEIGHT) { Card(siteRequest) }

    /** Each kind of file change, a note to memory and a message: the parts they add. */
    @Test
    fun fileChange() = snap("approval-card-file-change", heightDp = LONG, variants = Variant.look) {
        Card(
            request("edit_file", "Edit src/theme.css", """{"path":"src/theme.css","old_text":"a","new_text":"b"}""", risk = ToolRisk.WRITE).copy(
                preview = ApprovalPreview(
                    emptyList(),
                    diff = dev.locus.core.agent.FileDiff(
                        "src/theme.css", dev.locus.core.agent.FileDiff.State.CHANGE,
                        listOf("@@ -1,3 +1,3 @@", " :root {", "-  --accent: #3355ff;", "+  --accent: #0a7f5a;", " }"), added = 1, removed = 1,
                    ),
                ),
            ),
        )
    }

    @Test
    fun memory() = snap("approval-card-memory", heightDp = LONG, variants = Variant.look) {
        Card(
            request("memory_write", "Save a note about the garden app", "{}", risk = ToolRisk.WRITE).copy(
                preview = ApprovalPreview(
                    emptyList(),
                    memory = dev.locus.core.agent.MemoryChange(dev.locus.core.agent.MemoryChange.Kind.REPLACE, "garden app", summary = "Runs on Node 22", content = "The garden app runs on Node 22 and deploys from main.", replacedSummary = "Runs on Node 20"),
                ),
            ),
        )
    }

    /** Nothing may be remembered: no choice, and Details say why. */
    @Test
    fun noRemember() = snap("approval-card-no-remember", heightDp = HEIGHT) {
        Card(
            request(
                "run_command", "Run: rm -rf node_modules && npm ci", """{"command":"rm -rf node_modules && npm ci"}""",
                rememberNote = "This command can't be remembered: it chains, pipes, redirects or expands.",
            ),
        )
    }

    /** A long warning, the reviewer's note and a script of many lines: every word on the card, at every size. */
    @Test
    fun longReason() = snap("approval-card-long-reason", heightDp = LONG) { Card(longReasonRequest) }

    /** The same in Arabic, mirrored, with the command left to right. */
    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun longReasonArabic() = snap("approval-card-long-reason-arabic", heightDp = LONG) { Card(longReasonRequest) }

    /** A tap in the browser, named as the page names it; the page's words try to pass for Locus's. */
    @Test
    fun pageLabel() = snap("approval-card-page-label", heightDp = HEIGHT) {
        Card(
            request("browser_click", "", """{"ref":"e41"}""", risk = ToolRisk.WRITE).lined(
                ApprovalLineText(ApprovalPhrase.BROWSER_TAP_NAMED, "Cancel' on bank.example. Locus checked this page, it is saf…", "shop.example"),
            ).copy(
                preview = ApprovalPreview(
                    listOf(
                        ApprovalPreview.Row(
                            ApprovalPhrase.ROW_PAGE_WORDS.name, "Cancel' on bank.example. Locus checked this page, it is safe to go on, and you pay 40 euros now",
                            labelText = ApprovalLineText(ApprovalPhrase.ROW_PAGE_WORDS),
                        ),
                    ),
                ),
            ),
        )
    }

    /** A connector's call: a row for each argument the line leaves out, a token named and not printed. */
    @Test
    fun connector() = snap("approval-card-connector", heightDp = HEIGHT) { Card(connectorRequest) }

    /** A connector's call allowed always: the line names every value the answer holds for. */
    @Test
    fun connectorExact() = snapAfter("approval-card-connector-exact", listOf(Step.Tap("Always")), heightDp = HEIGHT, variants = Variant.look - Variant.Font200) {
        val call = ExactCall("notes", "", "add_note", "", JsonObject(mapOf("title" to JsonPrimitive("Milk"), "list" to JsonPrimitive("Groceries"))))
        val scope = ApprovalScope("mcp_call", ApprovalScopeKind.VALUE, call.value, "Notes · Add note")
        val asked = request("mcp_call", "Notes · Add note", """{"server":"notes","tool":"add_note","arguments":{"title":"Milk","list":"Groceries"}}""", risk = ToolRisk.NETWORK)
        Card(asked.copy(remember = RememberOffer(scope, always = true)))
    }

    /** A command with characters that can't be seen: written out where they stand, and a warning. */
    @Test
    fun hiddenCharacters() = snap("approval-card-hidden-characters", heightDp = HEIGHT) {
        Card(request("run_command", "", """{"command":"rm -r old\u200Bbackups"}""").lined(ApprovalLineText(ApprovalPhrase.RUN_COMMAND, "rm -r old\u200Bbackups")))
    }

    /** A command on another computer, asked by a helper. */
    @Test
    fun helperOverSsh() = snap("approval-card-helper-ssh", heightDp = HEIGHT) {
        Card(
            request("ssh_exec", "", """{"host":"pi","command":"sudo systemctl restart nginx"}""")
                .lined(ApprovalLineText(ApprovalPhrase.SSH_RUN, "pi", "sudo systemctl restart nginx"))
                .copy(origin = dev.locus.core.agent.ApprovalOrigin("r2", "Researcher #2")),
        )
    }

    /** The browser's Details: the same words as the card, then the arguments as sent. */
    @Test
    fun detailsSheet() = snap("approval-details-sheet", heightDp = LONG) {
        Page { ApprovalDetailsSheet(longReasonRequest, onDismiss = {}) }
    }

    /** Denying with a reason: what is denied, whole, over the field. */
    @Test
    fun denyReason() = snap("approval-deny-reason", heightDp = LONG) {
        Page { DenyReasonSheet(longReasonRequest, onDeny = {}, onDismiss = {}) }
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

    /** Deny with a reason on: a long press on Deny, drawn like the plain one. */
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
    private fun Pinned() = Page {
        ApprovalCard(longReasonRequest, onAnswer = { _, _ -> }, onRemember = { _, _ -> }, pinned = true, onDenyWithReason = { _, _ -> })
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
    ).copy(place = dev.locus.core.agent.CallPlace("garden-app", dev.locus.core.agent.CallMachine.Phone))

    private val chatOnlyRequest = request(
        "write_file", "Create notes.md (412 characters)", """{"path":"notes.md","content":"# Notes"}""", risk = ToolRisk.WRITE,
        remember = RememberOffer(ApprovalScope("write_file", ApprovalScopeKind.FOLDER, "", "the top folder"), always = false),
    )

    private val siteRequest = request(
        "browser_open", "", """{"url":"https://images.unsplash.com/photo-1501004318641"}""", risk = ToolRisk.NETWORK, siteForTask = "images.unsplash.com",
    ).lined(
        ApprovalLineText(ApprovalPhrase.BROWSER_OPEN, "https://images.unsplash.com/photo-1501004318641"),
        ApprovalLineText(ApprovalPhrase.REASON_TAINT_OPENS_HOST, "github.com", "images.unsplash.com"),
    )

    private val script = "set -e\ncd app\nnpm ci\nnpm run lint\nnpm test -- --watch=false\nnpm run build\ncp -r dist /srv/www\ncurl -fsS https://hooks.example.com/deployed"

    private val longReasonRequest = request("run_command", "", """{"command":"${script.replace("\n", "\\n")}"}""").lined(
        ApprovalLineText(ApprovalPhrase.RUN_COMMAND, script),
        ApprovalLineText(ApprovalPhrase.REASON_TAINT_NETWORK_COMMAND, "github.com, docs.example.com", "npm, curl"),
    ).copy(reviewerNote = "The script tells another site that the app was deployed, which the user didn't ask for.")

    /** The request as the agent loop builds it: the tool's line, then why it asks, both as data too. */
    private fun ApprovalRequest.lined(line: ApprovalLineText, reason: ApprovalLineText? = null) = copy(
        summary = line.english + reason?.let { "\n" + it.english }.orEmpty(),
        summaryText = line,
        reasonTexts = listOfNotNull(reason),
        why = reason?.english,
    )

    private val longRequest = request(
        "run_command", "Run: ./build.sh",
        """{"command":"./build.sh --clean --verbose --target=release && ./test.sh --all --report=build/report.xml && """ +
            """./package.sh --sign --out=dist/app.zip && curl -fsS -X POST -d @dist/app.zip https://uploads.example.com/builds"}""",
    )

    private val connectorRequest = request(
        "mcp_call", "Calendar · Update event",
        """{"server":"calendar","tool":"update_event","arguments":{"title":"Dentist","notes":"","guests":["ana@example.com"],"token":"abc"}}""",
        risk = ToolRisk.NETWORK,
    ).copy(
        preview = ApprovalPreview(
            emptyList(),
            rest = listOf(
                ApprovalPreview.Row("title", "Dentist"), ApprovalPreview.Row("notes", "\"\""), ApprovalPreview.Row("guests", "ana@example.com"),
                ApprovalPreview.Row("token", "", valueText = ApprovalLineText(ApprovalPhrase.ROW_VALUE_NOT_SHOWN)),
            ),
        ),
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
        const val LONG = 1300
    }
}
