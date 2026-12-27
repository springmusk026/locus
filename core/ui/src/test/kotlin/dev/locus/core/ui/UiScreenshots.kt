package dev.locus.core.ui

import dev.locus.core.agent.mcp.SignInPage
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import dev.locus.core.agent.integrations.Integrations
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.locus.core.agent.integrations.EmailCheck
import dev.locus.core.agent.integrations.EmailConfig
import dev.locus.core.agent.integrations.EmailConnectionTest
import dev.locus.core.agent.integrations.EmailForm
import dev.locus.core.agent.integrations.MailKind
import dev.locus.core.agent.integrations.MailSecurity
import dev.locus.core.agent.integrations.ServerCheck
import dev.locus.core.data.integrations.SavedEmail
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.MessagingException
import javax.net.ssl.SSLHandshakeException
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.Spacing
import dev.locus.core.agent.prompt.PromptField
import dev.locus.core.model.SavedPrompt
import dev.locus.core.model.SavedWorkflow
import dev.locus.core.model.SshAuth
import dev.locus.core.model.TelegramRemoteSettings
import dev.locus.core.model.Workflow
import dev.locus.core.model.WorkflowCheck
import dev.locus.core.model.WorkflowParam
import dev.locus.core.model.WorkflowParamType
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.Variant
import kotlinx.coroutines.flow.flowOf
import org.junit.Test

/** The sheets several features share: Telegram setup, workflows, and SSH sign-in fields. */
class UiScreenshots : ScreenshotTest() {

    // ---- Telegram

    @Test
    fun telegramNew() = snap("telegram-sheet", heightDp = 1000) {
        TelegramSheet(Integrations.telegram, hasKey = false, actions = TelegramActions.None, onDismiss = {})
    }

    @Test
    fun telegramConnected() = snap("telegram-sheet-connected", heightDp = 1500) {
        val actions = TelegramActions(
            savedChatId = { done -> done(48_213_907L) },
            findChats = { _, _ -> },
            test = { _, _, _ -> },
            save = { _, _, _ -> },
            remove = {},
            remote = flowOf(TelegramRemoteSettings(approvals = true)),
        )
        TelegramSheet(Integrations.telegram, hasKey = true, actions = actions, onDismiss = {})
    }

    @Test
    fun telegramGroupChat() = snap("telegram-sheet-group", heightDp = 1100) {
        // A saved group chat (negative id): no Remote section, and the group warning.
        val actions = TelegramActions(
            savedChatId = { done -> done(-1_002_174_335_901L) },
            findChats = { _, _ -> },
            test = { _, _, _ -> },
            save = { _, _, _ -> },
            remove = {},
            remote = flowOf(TelegramRemoteSettings()),
        )
        TelegramSheet(Integrations.telegram, hasKey = true, actions = actions, onDismiss = {})
    }

    @Test
    fun telegramFound() = snapAfter("telegram-sheet-found", listOf(Step.Tap("Find my chat")), heightDp = 1500) {
        TelegramSheet(Integrations.telegram, hasKey = true, actions = finding(null), onDismiss = {})
    }

    // ---- Gotify and Webhook

    @Test
    fun gotifyNew() = snap("gotify-sheet", heightDp = 1000) {
        ReachMeSheet(Integrations.gotify, hasKey = false, actions = ReachMeActions.None, onDismiss = {}, initial = ReachMeForm())
    }

    @Test
    fun gotifySaved() = snap("gotify-sheet-saved", heightDp = 1100) {
        ReachMeSheet(
            Integrations.gotify, hasKey = true, actions = ReachMeActions.None, onDismiss = {},
            initial = ReachMeForm(url = "https://push.example.com", note = dev.locus.core.designsystem.UiText.Res(R.string.ui_reachme_test_sent)),
        )
    }

    @Test
    fun gotifyLanError() = snap("gotify-sheet-lan-error", heightDp = 1200) {
        // A LAN server over http (the caution banner) whose test was refused.
        ReachMeSheet(
            Integrations.gotify, hasKey = false, actions = ReachMeActions.None, onDismiss = {},
            initial = ReachMeForm(
                url = "http://192.168.1.20:8080", secret = "AbCdEf1234567.8",
                error = dev.locus.core.designsystem.UiText.Res(dev.locus.core.data.R.string.data_reachme_gotify_refused, "192.168.1.20:8080", 401),
            ),
        )
    }

    @Test
    fun gotifyBadAddress() = snap("gotify-sheet-bad-address", heightDp = 1000) {
        ReachMeSheet(Integrations.gotify, hasKey = false, actions = ReachMeActions.None, onDismiss = {}, initial = ReachMeForm(url = "http://push.example.com"))
    }

    @Test
    fun webhookNew() = snap("webhook-sheet", heightDp = 1200) {
        ReachMeSheet(Integrations.webhook, hasKey = false, actions = ReachMeActions.None, onDismiss = {}, initial = ReachMeForm(url = "https://hooks.example.com/locus", secret = "Zk3vQ9-aP2mX7rT1bW8yL0nC5dE6fG4h"))
    }

    @Test
    fun webhookSavedUnsigned() = snap("webhook-sheet-unsigned", heightDp = 1000) {
        ReachMeSheet(Integrations.webhook, hasKey = true, actions = ReachMeActions.None, onDismiss = {}, initial = ReachMeForm(url = "https://n8n.example.com/webhook/locus?src=phone", sign = false))
    }

    @Test
    fun webhookSavedSigned() = snap("webhook-sheet-saved", heightDp = 1200) {
        ReachMeSheet(Integrations.webhook, hasKey = true, actions = ReachMeActions.None, onDismiss = {}, initial = ReachMeForm(url = "https://hooks.example.com/locus", savedSecret = true))
    }

    // ---- MCP sign-in

    @Test
    fun mcpSignIn() = snap("mcp-sign-in", heightDp = 700) {
        val consent = remember { McpSignInConsent() }
        LaunchedEffect(consent) { consent.ask(SignInPage("mcp.example.com", "accounts.example.org")) }
        McpSignInSheet(consent, onCancel = {})
    }

    // ---- Matrix

    @Test
    fun matrixNew() = snap("matrix-sheet", heightDp = 1400) {
        ReachMeSheet(Integrations.matrix, hasKey = false, actions = ReachMeActions.None, onDismiss = {}, initial = ReachMeForm())
    }

    @Test
    fun matrixChecking() = snap("matrix-sheet-checking", heightDp = 1400) {
        ReachMeSheet(
            Integrations.matrix, hasKey = false, actions = ReachMeActions.None, onDismiss = {},
            initial = ReachMeForm(url = "matrix.example.org", secret = "syt_Ym90_AbCdEfGhIjKlMnOpQrSt_0a1b2c", room = "#alerts:example.org", running = "test"),
        )
    }

    @Test
    fun matrixSent() = snap("matrix-sheet-saved", heightDp = 1400) {
        ReachMeSheet(
            Integrations.matrix, hasKey = true, actions = ReachMeActions.None, onDismiss = {},
            initial = ReachMeForm(
                url = "https://matrix.example.org", room = "!AbCdEf:example.org",
                note = dev.locus.core.designsystem.UiText.Res(R.string.ui_reachme_matrix_test_sent, "@locus:example.org"),
            ),
        )
    }

    @Test
    fun matrixEncrypted() = snap("matrix-sheet-encrypted", heightDp = 1400) {
        ReachMeSheet(
            Integrations.matrix, hasKey = false, actions = ReachMeActions.None, onDismiss = {},
            initial = ReachMeForm(url = "https://matrix.example.org", secret = "syt_Ym90_AbCdEfGhIjKlMnOpQrSt_0a1b2c", room = "#family:example.org", encrypted = true),
        )
    }

    @Test
    fun matrixNotJoined() = snap("matrix-sheet-not-joined", heightDp = 1400) {
        ReachMeSheet(
            Integrations.matrix, hasKey = false, actions = ReachMeActions.None, onDismiss = {},
            initial = ReachMeForm(
                url = "https://matrix.example.org", secret = "syt_Ym90_AbCdEfGhIjKlMnOpQrSt_0a1b2c", room = "alerts",
                error = dev.locus.core.designsystem.UiText.Res(dev.locus.core.data.R.string.data_reachme_matrix_not_joined, "@locus:example.org"),
            ),
        )
    }

    // ---- Email

    private val gmail = EmailForm().withAddress("agent@gmail.com").copy(password = "abcdefghijklmnop", name = "Locus Agent")

    private val custom = EmailForm().withAddress("agent@example.org").copy(password = "pw")
        .withHost(MailKind.IMAP, "mail.example.org").withHost(MailKind.SMTP, "mail.example.org")
        .withSecurity(MailKind.SMTP, MailSecurity.STARTTLS)

    @Composable
    private fun Email(state: EmailSheetState, hasKey: Boolean = false, actions: EmailActions = EmailActions.None) {
        EmailSheet(Integrations.email, hasKey = hasKey, actions = actions, onDismiss = {}, state = state)
    }

    @Test
    fun emailEmpty() = snap("email-sheet", heightDp = 1000) { Email(remember { EmailSheetState() }) }

    @Test
    fun emailGmail() = snap("email-sheet-gmail", heightDp = 1050) { Email(remember { EmailSheetState(gmail) }) }

    @Test
    fun emailServers() = snap("email-sheet-servers", heightDp = 1500) { Email(remember { EmailSheetState(gmail, serversOpen = true) }) }

    @Test
    fun emailCustomDomain() = snap("email-sheet-custom", heightDp = 1600) { Email(remember { EmailSheetState(custom) }) }

    @Test
    fun emailInvalid() = snap("email-sheet-invalid", heightDp = 1600) {
        Email(remember { EmailSheetState(custom.withHost(MailKind.IMAP, "imaps://mail.example.org").withPort(MailKind.SMTP, "99999")) })
    }

    @Test
    fun emailOutlook() = snap("email-sheet-outlook", heightDp = 1100) {
        Email(remember { EmailSheetState(EmailForm().withAddress("agent@outlook.com")) })
    }

    @Test
    fun emailTesting() = snap("email-sheet-testing", heightDp = 1250) {
        Email(remember { EmailSheetState(gmail).apply { running = EmailRun.TEST } })
    }

    @Test
    fun emailTestPassed() = snap("email-sheet-test-passed", heightDp = 1250) {
        Email(remember { EmailSheetState(gmail).apply { check = EmailCheck(ServerCheck.Passed, ServerCheck.Passed) } })
    }

    @Test
    fun emailTestFailed() = snap("email-sheet-test-failed", heightDp = 1350) {
        val account = EmailConfig.parse(gmail.toConfig("abcdefghijklmnop"))
        val signIn = EmailConnectionTest.explain(MailKind.IMAP, account.imap!!, AuthenticationFailedException("535"), account)
        val tls = EmailConnectionTest.explain(MailKind.SMTP, account.smtp, MessagingException("x", SSLHandshakeException("handshake")), account)
        Email(remember { EmailSheetState(gmail).apply { check = EmailCheck(signIn, tls) } })
    }

    /** At 200% the long states run past a phone's height; these show their whole length. */
    @Test
    fun emailLongAtLargeFont() {
        val large = listOf(Variant.Font200)
        snap("email-sheet-servers-tall", heightDp = 2900, variants = large) { Email(remember { EmailSheetState(gmail, serversOpen = true) }) }
        snap("email-sheet-invalid-tall", heightDp = 3400, variants = large) {
            Email(remember { EmailSheetState(custom.withHost(MailKind.IMAP, "imaps://mail.example.org").withPort(MailKind.SMTP, "99999")) })
        }
        snap("email-sheet-test-failed-tall", heightDp = 2600, variants = large) {
            val account = EmailConfig.parse(gmail.toConfig("abcdefghijklmnop"))
            val signIn = EmailConnectionTest.explain(MailKind.IMAP, account.imap!!, AuthenticationFailedException("535"), account)
            val tls = EmailConnectionTest.explain(MailKind.SMTP, account.smtp, MessagingException("x", SSLHandshakeException("handshake")), account)
            Email(remember { EmailSheetState(gmail).apply { check = EmailCheck(signIn, tls) } })
        }
    }

    @Test
    fun emailSaved() = snap("email-sheet-saved", heightDp = 1050) {
        val saved = EmailForm.of(EmailConfig.parse("smtps://agent@fastmail.com:pw@smtp.fastmail.com:465 imaps://imap.fastmail.com:993 Locus Agent"))
        Email(remember { EmailSheetState() }, hasKey = true, actions = EmailActions({ it(SavedEmail(saved, null)) }, { _, _ -> }, { _, _ -> }, { _, _ -> }, {}))
    }

    @Test
    fun emailSavedUnreadable() = snap("email-sheet-unreadable", heightDp = 1150) {
        Email(
            remember { EmailSheetState() },
            hasKey = true,
            actions = EmailActions({ it(SavedEmail(null, "SMTP URL must start with smtps:// or smtp://.")) }, { _, _ -> }, { _, _ -> }, { _, _ -> }, {}),
        )
    }

    // ---- Workflows

    private val invoices = Workflow(
        id = "monthly-invoices",
        name = "Monthly invoice summary",
        description = "Totals last month's invoices by vendor and flags anything over budget.",
        goal = "Read every PDF invoice in the folder, total them by vendor and write a summary with anything over the budget flagged.",
        parameters = listOf(
            WorkflowParam("folder", "Invoices folder", WorkflowParamType.PATH, default = "documents/invoices/2026-10"),
            WorkflowParam("budget", "Monthly budget (EUR)", WorkflowParamType.NUMBER, default = "2500"),
            WorkflowParam("currency", "Report currency", WorkflowParamType.CHOICE, default = "EUR", options = listOf("EUR", "USD", "GBP")),
            WorkflowParam("email_accountant", "Email the accountant", WorkflowParamType.BOOLEAN, default = "false", required = false),
        ),
        steps = listOf(
            "List the PDFs in the invoices folder",
            "Extract vendor, date and totals from each with pdf-tools",
            "Total by vendor and compare with the budget",
            "Write summary.md next to the invoices",
        ),
        tools = listOf("list_files", "read_file", "run_command", "write_file"),
        approvals = listOf("write_file"),
        checks = listOf(
            WorkflowCheck(WorkflowCheck.CheckKind.FILE_CHANGED, "Summary written", "documents/invoices/2026-10/summary.md"),
            WorkflowCheck(WorkflowCheck.CheckKind.AGENT, "Every invoice is counted once"),
        ),
        expectedOutput = "summary.md with a table of vendors and totals, and a line for each vendor over budget.",
    )

    private val deploy = Workflow(
        id = "deploy-preview",
        name = "Deploy a preview",
        goal = "Build the site and deploy a Netlify preview for the current branch, then post the link.",
        parameters = listOf(WorkflowParam("branch", "Branch", WorkflowParamType.TEXT, default = "main")),
        steps = listOf("Run npm ci and npm run build", "Deploy dist/ as a Netlify preview", "Reply with the preview URL"),
        tools = listOf("run_command", "netlify_deploy"),
        approvals = listOf("netlify_deploy"),
        checks = listOf(WorkflowCheck(WorkflowCheck.CheckKind.BUILD_PASS, "Build passes", "npm run build")),
    )

    @Test
    fun editorDrafting() = snap("workflow-editor-drafting", heightDp = 500) {
        WorkflowEditorSheet(WorkflowDraftState.Drafting, projectName = null, onSave = { _, _, _ -> }, onDismiss = {})
    }

    @Test
    fun editor() = snap("workflow-editor", heightDp = 2600) {
        WorkflowEditorSheet(WorkflowDraftState.Ready(invoices, projectId = null), projectName = "Bookkeeping", onSave = { _, _, _ -> }, onDismiss = {})
    }

    @Test
    fun editorArabic() = snap("workflow-editor-arabic", heightDp = 2600) {
        val report = Workflow(
            id = "report", name = "تقرير (أسبوعي).", description = "ملخص قصير لما حدث.", goal = "اكتب تقريرًا عن الأسبوع (صفحة واحدة).",
            parameters = listOf(WorkflowParam(name = "topic", default = "الأخبار (اليوم)."), WorkflowParam(name = "folder", type = WorkflowParamType.PATH, default = "مشروع/reports")),
            expectedOutput = "صفحة واحدة.\nOne page (no more).",
        )
        WorkflowEditorSheet(WorkflowDraftState.Ready(report, projectId = null), projectName = null, onSave = { _, _, _ -> }, onDismiss = {})
    }

    @Test
    fun editorError() = snap("workflow-editor-error", heightDp = 2000) {
        WorkflowEditorSheet(
            WorkflowDraftState.Ready(deploy, projectId = "p1", replacing = "deploy-preview", error = "A workflow named “Deploy a preview” already exists in this project."),
            projectName = "Portfolio site",
            onSave = { _, _, _ -> },
            onDismiss = {},
        )
    }

    @Test
    fun run() = snap("workflow-run", heightDp = 1000) {
        WorkflowRunSheet(invoices, error = null, onRun = {}, onDismiss = {})
    }

    @Test
    fun runError() = snap("workflow-run-error", heightDp = 800) {
        WorkflowRunSheet(deploy, error = "Branch: there's no branch “feature/new-hero” in projects/portfolio.", onRun = {}, onDismiss = {}, actionLabel = "Run in a new chat")
    }

    @Test
    fun picker() = snap("workflow-picker", heightDp = 700) {
        WorkflowPickerSheet(
            listOf(SavedWorkflow(invoices), SavedWorkflow(deploy, projectId = "p1"), SavedWorkflow(invoices.copy(id = "weekly", name = "Weekly time sheet", description = ""))),
            projectName = "Portfolio site",
            onPick = {},
            onDismiss = {},
        )
    }

    @Test
    fun pickerEmpty() = snap("workflow-picker-empty", heightDp = 500) {
        WorkflowPickerSheet(emptyList(), projectName = null, onPick = {}, onDismiss = {})
    }

    // ---- The built-in research workflow (docs/design/deep-research.md)

    private val research = SavedWorkflow(dev.locus.core.agent.workflow.ResearchWorkflow.workflow, builtIn = true)

    @Test
    fun pickerWithResearch() = snap("workflow-picker-research", heightDp = 700) {
        WorkflowPickerSheet(listOf(research, SavedWorkflow(invoices), SavedWorkflow(deploy, projectId = "p1")), projectName = "Portfolio site", onPick = {}, onDismiss = {})
    }

    @Test
    fun researchRun() = snap("workflow-research-run", heightDp = 1500) {
        ResearchRunSheet(
            error = null, lacksTools = false, onRun = { _, _ -> }, onDismiss = {},
            initial = mapOf("question" to "Do heat pumps work well in cold climates?", "scope" to "Since 2022. Prefer energy.gov and iea.org"),
        )
    }

    @Test
    fun researchRunBudget() = snap("workflow-research-run-budget", heightDp = 1900) {
        ResearchRunSheet(
            error = null, lacksTools = false, onRun = { _, _ -> }, onDismiss = {},
            initial = mapOf("question" to "Which e-bike batteries last longest?", "depth" to "thorough"), initialEditing = true,
        )
    }

    @Test
    fun researchRunNoTools() = snap("workflow-research-run-no-tools", heightDp = 1500) {
        ResearchRunSheet(error = null, lacksTools = true, onRun = { _, _ -> }, onDismiss = {}, initial = mapOf("depth" to "quick"))
    }

    @Test
    fun researchSchedule() = snap("workflow-research-schedule", heightDp = 1300) {
        ResearchRunSheet(
            error = null, lacksTools = false, onRun = { _, _ -> }, onDismiss = {}, actionLabel = "Schedule", scheduled = true,
            initial = mapOf("question" to "What's new in solid-state batteries this week?", "scope" to "Prefer nature.com and arxiv.org"),
        )
    }

    // ---- SSH sign-in fields (inside Settings' and onboarding's machine forms)

    @Test
    fun sshAuth() = snap("ssh-auth-fields", heightDp = 1100) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Column(
            Modifier.padding(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.lg),
        ) {
            LocusCard {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                    SshAuthFields(SshAuth.KEY, {}, "", {}, "", {}, "", {}, needsSecret = true)
                }
            }
            LocusCard {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                    SshAuthFields(SshAuth.PASSWORD, {}, "", {}, "correct-horse-battery", {}, "", {}, needsSecret = false, secretNote = "Saved encrypted on this phone.")
                }
            }
            LocusCard {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                    SshAuthFields(SshAuth.NONE, {}, "", {}, "", {}, "", {}, needsSecret = false)
                }
            }
        } }
    }

    // ---- Saved prompts (docs/design/saved-prompts.md)

    private val prompts = listOf(
        SavedPrompt("a", "Translate", "Translate into {{field:Language|Spanish}}, keeping the tone:\n\n{{selection}}"),
        SavedPrompt("b", "Daily standup", "Write my standup for {{date}} from these notes:\n{{clipboard}}"),
        SavedPrompt("c", "Reply to an email", "Draft a reply to {{field:Who}} that says {{field:What to say}}. Keep it short."),
        SavedPrompt("d", "Explain like I'm new", "Explain this step by step, with no jargon."),
    )

    @Test
    fun promptEditor() = snap("prompt-editor", heightDp = 1500) {
        PromptEditorSheet(prompts[0], error = null, onSave = {}, onDismiss = {})
    }

    /** Words typed in Arabic in an English app, and a paragraph of English among them (docs/design/localization.md). */
    @Test
    fun promptEditorArabic() = snap("prompt-editor-arabic", heightDp = 1500) {
        PromptEditorSheet(SavedPrompt("a", "ملخص (قصير).", "لخّص {{clipboard}} في 3 نقاط (بالعربية).\nKeep the names in English (as written).\nثم اقترح عنوانًا."), error = null, onSave = {}, onDismiss = {})
    }

    /** Variables that can't be filled in: the box is red, each problem is named, and Save is off. */
    @Test
    fun promptEditorInvalid() = snap("prompt-editor-invalid", heightDp = 1600) {
        PromptEditorSheet(
            SavedPrompt("e", "Weekly report", "Summarise {{week}} for {{field:Team}}.\nSigned {{field:}} on {{date"),
            error = null, onSave = {}, onDismiss = {},
        )
    }

    @Test
    fun promptEditorNew() = snap("prompt-editor-new", heightDp = 1200) {
        PromptEditorSheet(null, error = "Couldn't save the prompt. Try again.", onSave = {}, onDismiss = {})
    }

    @Test
    fun promptPicker() = snap("prompt-picker", heightDp = 1200) {
        PromptPickerSheet(prompts, onPick = {}, onNew = {}, onDismiss = {})
    }

    @Test
    fun promptPickerFiltered() = snap("prompt-picker-filtered", heightDp = 900) {
        PromptPickerSheet(prompts, onPick = {}, onNew = {}, onDismiss = {}, initialQuery = "tra")
    }

    @Test
    fun promptPickerNoMatch() = snap("prompt-picker-no-match", heightDp = 800) {
        PromptPickerSheet(prompts, onPick = {}, onNew = {}, onDismiss = {}, initialQuery = "invoice")
    }

    @Test
    fun promptPickerEmpty() = snap("prompt-picker-empty", heightDp = 800) {
        PromptPickerSheet(emptyList(), onPick = {}, onNew = {}, onDismiss = {}, onStarters = {})
    }

    /** Starter prompts by role: students first, one already added (by its name), Add all for the rest. */
    @Test
    fun starterPrompts() = snap("starter-prompts", heightDp = 1500) {
        StarterPromptsSheet(saved = listOf(SavedPrompt("s", "Quiz me on a PDF", "Quiz me.")), onAdd = {}, onDismiss = {})
    }

    /** Every starter of a role added: no Add all, a check on each. */
    @Test
    fun starterPromptsAllAdded() = snap("starter-prompts-all-added", heightDp = 1500) {
        val resources = androidx.compose.ui.platform.LocalResources.current
        StarterPromptsSheet(saved = StarterPrompts.of(StarterRole.STUDENTS).map { it.toSaved(resources) }, onAdd = {}, onDismiss = {}, error = "Couldn't add the prompts. Try again.")
    }

    /** A prompt's blanks: two fields, one with a default, and the clipboard it needed was empty. */
    @Test
    fun promptForm() = snap("prompt-form", heightDp = 1300) {
        PromptFormSheet(
            id = "reply",
            name = "Reply to an email",
            fields = listOf(PromptField("Who", null), PromptField("Tone", "friendly")),
            askClipboard = true,
            askSelection = false,
            onInsert = {},
            onDismiss = {},
        )
    }
}
