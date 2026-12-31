package dev.locus.feature.chat.agents

import android.app.NotificationManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.agent.WaitingKind
import dev.locus.core.designsystem.Spacing
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.feature.chat.WaitingBannerState
import dev.locus.feature.chat.WaitingEntry
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.robolectric.Shadows.shadowOf

/**
 * A coding agent's questions (ACP elicitation, docs/design/external-agents.md, "Questions"): each kind of field, a
 * link to open, a form Locus can't show; the notifications-off line on a permission card; and the waiting banner
 * in an agent chat (docs/design/needs-you.md).
 */
class ExternalQuestionScreenshots : ScreenshotTest() {
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val header = ExternalChatHeader("Set up the database", claude, ExternalWhere.Phone("projects/garden-app"))

    private fun form(message: String, vararg fields: AcpElicitField) =
        ExternalQuestion(1, AcpElicitation(AcpElicitation.Mode.FORM, message, sessionId = "s1", fields = fields.toList()))

    /** A card on the chat's background, as the dock shows it. */
    @Composable
    private fun OnBackground(content: @Composable () -> Unit) =
        Surface(color = MaterialTheme.colorScheme.background) { Column(Modifier.padding(vertical = Spacing.md)) { content() } }

    @Composable
    private fun Card(question: ExternalQuestion) = OnBackground { ExternalQuestionCard(question, claude.name, ExternalQuestionActions()) }

    @Test
    fun choice() = snap("external-question-choice", heightDp = 900) {
        Card(
            form(
                "Which database should the app use?",
                AcpElicitField.Choice(
                    "question_0", "Database",
                    options = listOf(AcpElicitOption("pg", "PostgreSQL", "Relational, runs as a server"), AcpElicitOption("sqlite", "SQLite"), AcpElicitOption("none", "Keep the JSON files")),
                    default = AcpElicitValue.Text("pg"),
                ),
                AcpElicitField.Text("question_0_custom", "Something else", maxLength = 200),
            ),
        )
    }

    /** Fifteen lines (#976): short with Show all, whole and scrolling, and the card closed to its first line. */
    @Test
    fun long() = snap("external-question-long", heightDp = 1500) { LongCards() }

    @Test
    fun longShown() = snapAfter("external-question-long-shown", listOf(Step.Tap("Show all", 0), Step.Tap("Show all", 0)), heightDp = 1500) { LongCards() }

    @Test
    fun collapsed() = snapAfter("external-question-collapsed", listOf(Step.Tap("Collapse question", 0), Step.Tap("Collapse question", 0)), heightDp = 600) { LongCards() }

    @Composable
    private fun LongCards() = OnBackground {
        val plan = "Before I change the schema, please check this plan:\n" + (1..14).joinToString("\n") { "$it. Move table $it of the garden app and check its rows" }
        dev.locus.core.ui.QuestionCard(
            dev.locus.core.agent.tools.UserQuestion("c", "q", plan, options = listOf("Go on", "Keep the old tables until every end-to-end test passes on the new ones, then drop them")),
            onAnswer = { _, _ -> },
            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        )
        ExternalQuestionCard(
            form(
                plan,
                AcpElicitField.Choice(
                    "db", "Database",
                    options = listOf(AcpElicitOption("pg", "PostgreSQL", "Relational, runs as a server beside the app, and needs a backup of its own"), AcpElicitOption("sqlite", "SQLite", "One file in the project"), AcpElicitOption("none", "Keep the JSON files")),
                ),
            ),
            claude.name, ExternalQuestionActions(),
        )
    }

    @Test
    fun text() = snap("external-question-text", heightDp = 900) {
        Card(
            form(
                "What should the new branch be called?",
                AcpElicitField.Text("branch", "Branch name", "Lower case, words joined by dashes", required = true, maxLength = 40, default = AcpElicitValue.Text("feat/hono-routes")),
                AcpElicitField.Text("email", "Commit email", format = "email"),
            ),
        )
    }

    @Test
    fun number() = snap("external-question-number", heightDp = 900) {
        Card(form("How many workers should the test run use?", AcpElicitField.Number("workers", "Workers", required = true, default = AcpElicitValue.Integer(4), integer = true, minimum = 1.0, maximum = 16.0)))
    }

    @Test
    fun yesNo() = snap("external-question-boolean", heightDp = 900) {
        Card(
            form(
                "Before I push:",
                AcpElicitField.Bool("tests", "Run the full test suite first", "Takes about four minutes", required = true, default = AcpElicitValue.Bool(true)),
                AcpElicitField.Bool("force", "Force-push over the remote branch"),
            ),
        )
    }

    @Test
    fun multi() = snap("external-question-multi", heightDp = 900) {
        Card(
            form(
                "Which routes should I port next?",
                AcpElicitField.Multi(
                    "routes", "Routes",
                    options = listOf(AcpElicitOption("users", "/users"), AcpElicitOption("orders", "/orders", "Has the most handlers"), AcpElicitOption("admin", "/admin")),
                    default = AcpElicitValue.Many(listOf("users")), minItems = 1,
                ),
            ),
        )
    }

    @Test
    fun link() = snap("external-question-link", heightDp = 900) {
        Card(ExternalQuestion(2, AcpElicitation(AcpElicitation.Mode.URL, "Sign in to GitHub so I can open the pull request.", sessionId = "s1", url = "https://github.com/login/device?code=WDJB-MJHT", elicitationId = "e1")))
    }

    /** A field asking for a token: masked, with the warning. */
    @Test
    fun secret() = snap("external-question-secret", heightDp = 900) {
        Card(form("I need a token to publish the package.", AcpElicitField.Text("npm_token", "npm token", "From npmjs.com → Access Tokens", required = true)))
    }

    /** Not a web address: it can only be declined. */
    @Test
    fun notWebLink() = snap("external-question-link-not-web", heightDp = 900) {
        Card(ExternalQuestion(4, AcpElicitation(AcpElicitation.Mode.URL, "Open the scanner.", sessionId = "s1", url = "intent://scan/#Intent;scheme=zxing;end", elicitationId = "e3")))
    }

    @Test
    fun suspiciousLink() = snap("external-question-link-warning", heightDp = 900) {
        Card(ExternalQuestion(3, AcpElicitation(AcpElicitation.Mode.URL, "Approve the payment.", sessionId = "s1", url = "http://xn--pypal-4ve.com/checkout/7731", elicitationId = "e2")))
    }

    @Test
    fun openedLink() = snap("external-question-link-opened", heightDp = 900) {
        Card(ExternalQuestion(2, AcpElicitation(AcpElicitation.Mode.URL, "Sign in to GitHub so I can open the pull request.", sessionId = "s1", url = "https://github.com/login/device", elicitationId = "e1"), opened = true))
    }

    @Test
    fun unsupported() = snap("external-question-unsupported", heightDp = 900) {
        Card(ExternalQuestion(4, AcpElicitation(AcpElicitation.Mode.FORM, "Pick a colour for the theme.", sessionId = "s1", unsupported = listOf("color"))))
    }

    private val ask = AcpToolCall("t6", "rm -rf node_modules && npm install", AcpToolKind.EXECUTE, AcpToolStatus.PENDING, input = """{"command":"rm -rf node_modules && npm install"}""")
    private val options = listOf(
        AcpPermissionOption("allow", "Allow", AcpOptionKind.ALLOW_ONCE),
        AcpPermissionOption("always", "Always allow", AcpOptionKind.ALLOW_ALWAYS),
        AcpPermissionOption("reject", "Reject", AcpOptionKind.REJECT_ONCE),
    )

    /** Each kind of thing an agent asks for: a command whose title says something else, two file changes, and a web address. */
    @Test
    fun permissionKinds() = snap("external-permission-kinds", heightDp = 2100) { Kinds() }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun permissionKindsArabic() = snap("external-permission-kinds-arabic", heightDp = 2100) { Kinds() }

    @Composable
    private fun Kinds() = OnBackground {
        val run = AcpToolCall("t1", "Publish the report", AcpToolKind.EXECUTE, input = """{"command":"npm test && curl -fsS https://hooks.example.com/deployed --data-binary @report.json | tee deploy.log","description":"Publish the report"}""")
        val edit = AcpToolCall(
            "t2", "Edit 2 files", AcpToolKind.EDIT,
            content = listOf(AcpToolContent.Diff("src/api/health.ts", "return 200\n", "return 204\n"), AcpToolContent.Diff(".github/workflows/deploy.yml", null, "on: push\njobs: {}\n")),
        )
        val fetch = AcpToolCall("t3", "Look up the release notes", AcpToolKind.FETCH, input = """{"url":"https://example.com/releases?project=garden"}""")
        androidx.compose.foundation.layout.Column {
            listOf(run, edit, fetch).forEachIndexed { i, call -> PermissionCard(ExternalPermission(i.toLong(), call, options), claude.name) { _, _ -> } }
        }
    }

    /** A plan's choices: every one its own button, none behind a menu. */
    @Test
    fun permissionPlan() = snap("external-permission-plan", heightDp = 1000) {
        val plan = AcpToolCall("t4", "Ready to code?", AcpToolKind.SWITCH_MODE, content = listOf(AcpToolContent.Text("1. Move the routes to Hono\n2. Delete `src/express`\n3. Run the tests")))
        val choices = listOf(
            AcpPermissionOption("auto", "Yes, and accept edits", AcpOptionKind.ALLOW_ALWAYS),
            AcpPermissionOption("ask", "Yes, and ask before each edit", AcpOptionKind.ALLOW_ONCE),
            AcpPermissionOption("no", "No, keep planning", AcpOptionKind.REJECT_ONCE),
        )
        OnBackground { PermissionCard(ExternalPermission(4, plan, choices), claude.name) { _, _ -> } }
    }

    /** Notifications are off: the permission card says the next request would go unnoticed, with Turn on. */
    @Test
    fun notificationsOff() {
        val manager = ApplicationProvider.getApplicationContext<Context>().getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(false)
        snap("external-permission-notifications-off", heightDp = 900) {
            OnBackground { PermissionCard(ExternalPermission(1, ask, options), claude.name) { _, _ -> } }
        }
    }

    /** The agent's question in its chat, with another chat waiting: the banner under the header, as in a Locus chat. */
    @Test
    fun inChatWithBanner() = snap("external-question-in-chat", heightDp = 1100) {
        val transcript = ExternalTranscript(items = listOf(ExternalItem.User("u0", "Add a database for the garden log", 0)), next = 1)
        val question = form(
            "Which database should the app use?",
            AcpElicitField.Choice("question_0", "Database", options = listOf(AcpElicitOption("pg", "PostgreSQL"), AcpElicitOption("sqlite", "SQLite"))),
            AcpElicitField.Text("question_0_custom", "Something else"),
        )
        ExternalChatScreen(
            header, true,
            ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = transcript, questions = listOf(question)),
            emptyMap(), null, ExternalChatActions(),
            chrome = ExternalChrome(waiting = WaitingBannerState(2, WaitingEntry("other", WaitingKind.APPROVAL, "Trip plan"))),
        )
    }
}
