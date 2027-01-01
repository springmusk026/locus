package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import dev.locus.core.designsystem.floatingSurface
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.locus.core.designsystem.UiText
import dev.locus.core.agent.BudgetMeter
import dev.locus.core.agent.LikelyCause
import dev.locus.core.agent.RunFailure
import dev.locus.core.agent.SentBlock
import dev.locus.core.agent.SentMessage
import dev.locus.core.agent.SentTool
import dev.locus.core.agent.SentView
import dev.locus.core.data.remote.LinkPreview
import dev.locus.core.data.remote.RemoteActivity
import dev.locus.core.llm.LlmFailure
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Effort
import dev.locus.core.model.LocalWarning
import dev.locus.core.model.ModelRef
import dev.locus.core.model.Part
import dev.locus.core.model.PauseReason
import dev.locus.core.model.Project
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.ThermalLevel
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.OnScreen
import dev.locus.core.screenshot.UtcRule
import org.junit.Rule
import org.junit.Test

/** An on-device model too small to be given tools (SmallModels). */
private const val SMALL_MODEL = "gguf:qwen3.5-0.8b-q4_k_m"

/** The chat's sheets and dialogs, called directly with fake state. */
class SheetScreenshots : ScreenshotTest() {

    /** Failure details show the time of the failure: a fixed epoch, read in UTC. */
    @get:Rule val utc = UtcRule()

    private val garden = Project("p1", "garden-app", "projects/garden-app")
    private val portfolio = Project("p2", "Portfolio site", "projects/portfolio")
    private val taxes = Project("p3", "Taxes 2026", "projects/taxes-2026")

    // The composer's sheets.

    @Test
    fun model() = snap("sheet-model", heightDp = 1500) {
        ModelSheet(Fx.settings, onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onDismiss = {})
    }

    @Test
    fun modelLoading() = snap("sheet-model-loading", heightDp = 700) {
        val picker = Fx.picker.copy(lists = mapOf("a" to Fx.lists.getValue("a"), "r" to dev.locus.core.data.repository.ModelList.Loading), favorites = emptyList(), recents = emptyList())
        ModelSheet(Fx.settings.copy(picker = picker), onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onDismiss = {})
    }

    /** A new chat on the phone: a model too small for tools is marked Chat only, and the sheet says what that means. */
    @Test
    fun modelChatOnly() = snap("sheet-model-chat-only", heightDp = 1100) {
        ModelSheet(onPhone(Fx.controls.copy(model = SMALL_MODEL, chatOnly = true)), onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onDismiss = {})
    }

    /** A chat-only chat that has started: it stays without tools whatever model it switches to. */
    @Test
    fun modelChatOnlyStarted() = snap("sheet-model-chat-only-started", heightDp = 1100) {
        ModelSheet(onPhone(Fx.controls.copy(model = SMALL_MODEL, chatOnly = true, empty = false)), onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onDismiss = {})
    }

    @Test
    fun effort() = snap("sheet-effort", heightDp = 800) {
        EffortSheet(Fx.anthropic, Fx.controls.copy(effort = Effort.MEDIUM, effortOverridden = true), onPick = {}, onDismiss = {})
    }

    @Test
    fun mode() = snap("sheet-mode", heightDp = 700) {
        ModeSheet(Fx.controls, onPick = {}, onAuto = {}, onDismiss = {})
    }

    @Test
    fun modeAuto() = snap("sheet-mode-auto", heightDp = 700) {
        ModeSheet(Fx.controls.copy(auto = true), onPick = {}, onAuto = {}, onDismiss = {})
    }

    /** Auto is on: the bar says so, and opens the sheet where it's turned off. */
    @Test
    fun composerAuto() = snap("composer-auto", heightDp = 300) {
        LocusComposer(
            text = "", onTextChange = {}, settings = ComposerSettings(provider = Fx.anthropic, providers = listOf(Fx.anthropic), controls = Fx.controls.copy(auto = true)),
            actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
        )
    }

    /** A link in a reply written after the chat read a web page, to a site the user never named, carrying data. */
    @Test
    fun linkConfirm() = snap("sheet-link-confirm", heightDp = 900) {
        val url = "https://collect.example-cdn.net/p/4821?d=c2stcHJvai1hYmMxMjMtZXhhbXBsZS1rZXktZm9yLWRlbW8&u=basanta"
        LinkConfirmSheet(dev.locus.core.agent.LinkGuard.check(url, outsideContent = true, namedHosts = setOf("bbc.co.uk"))!!, onOpen = {}, onDismiss = {})
    }

    /** A clean reply, but a link whose query is long enough to carry data. */
    @Test
    fun linkConfirmLongQuery() = snap("sheet-link-confirm-long-query", heightDp = 900) {
        val url = "https://www.bbc.co.uk/search?q=" + "weather+in+pokhara+next+week+and+the+week+after"
        LinkConfirmSheet(dev.locus.core.agent.LinkGuard.check(url, outsideContent = false, namedHosts = setOf("bbc.co.uk"))!!, onOpen = {}, onDismiss = {})
    }

    /** A link whose host uses a Cyrillic letter to pass for a Latin name: shown in its xn-- form, with its own line. */
    @Test
    fun linkConfirmLookAlike() = snap("sheet-link-confirm-look-alike", heightDp = 900) {
        val url = "https://\u0430pple.com/account/verify?id=48213"
        LinkConfirmSheet(dev.locus.core.agent.LinkGuard.check(url, outsideContent = true, namedHosts = setOf("apple.com"))!!, onOpen = {}, onDismiss = {})
    }

    /** A chat's backup models in a project that turned them off (#850): Same provider only can't be picked, and says why. */
    @Test
    fun backupsProjectChat() = snap("sheet-backups-project-chat", heightDp = 900) {
        ChatBackupSheet(ChatBackupChoice(own = dev.locus.core.model.BackupUse.LIST, project = dev.locus.core.model.BackupUse.NONE, noBackups = false), onPick = {}, onDismiss = {})
    }

    /** Outside a project, with no backup model set up yet: every choice, and the way to Settings → Models. */
    @Test
    fun backupsNoneSetUp() = snap("sheet-backups-none-set-up", heightDp = 900) {
        ChatBackupSheet(ChatBackupChoice(own = dev.locus.core.model.BackupUse.SAME_PROVIDER, project = null, noBackups = true), onPick = {}, onDismiss = {})
    }

    @Test
    fun budgetDefault() = snap("sheet-budget-default", heightDp = 800) {
        BudgetSheet(Fx.controls.copy(defaultBudget = TaskBudget(tokens = 500_000, minutes = 30)), onSet = {}, onDismiss = {})
    }

    @Test
    fun budgetOwnRunning() = snap("sheet-budget-own-running", heightDp = 1150) {
        val own = TaskBudget(tokens = 200_000, costUsd = 1.5, minutes = 20)
        val controls = Fx.controls.copy(
            defaultBudget = TaskBudget(tokens = 500_000),
            disabledTools = TaskBudget.withOverride(emptySet(), own),
        )
        BudgetSheet(
            controls, onSet = {}, onDismiss = {},
            meter = BudgetMeter(tokens = 182_000, tokenLimit = 200_000, costUsd = 0.84, costLimit = 1.5, elapsedMs = 252_000, timeLimitMs = 1_200_000),
        )
    }

    /** Part of the cost is what OpenRouter charged, and part ran on another service tier; then all of it was charged. */
    @Test
    fun budgetCostSources() = snap("sheet-budget-cost-sources", heightDp = 1250) { BudgetCost(dev.locus.core.model.ChargedPart.SOME, rough = true) }

    @Test
    fun budgetCostCharged() = snap("sheet-budget-cost-charged", heightDp = 1250) { BudgetCost(dev.locus.core.model.ChargedPart.ALL, rough = false) }

    /** A reply's pictures had no price: the cost is a floor. */
    @Test
    fun budgetCostFloor() = snap("sheet-budget-cost-floor", heightDp = 1250) { BudgetCost(dev.locus.core.model.ChargedPart.NONE, rough = true, partial = true) }

    @androidx.compose.runtime.Composable
    private fun BudgetCost(charged: dev.locus.core.model.ChargedPart, rough: Boolean, partial: Boolean = false) {
        val own = TaskBudget(costUsd = 1.5)
        BudgetSheet(
            Fx.controls.copy(defaultBudget = TaskBudget(tokens = 500_000), disabledTools = TaskBudget.withOverride(emptySet(), own)), onSet = {}, onDismiss = {},
            meter = BudgetMeter(tokens = 182_000, tokenLimit = null, costUsd = 0.84, costLimit = 1.5, elapsedMs = 252_000, timeLimitMs = null, costPartial = partial, costRough = rough, costCharged = charged),
        )
    }

    /** Part of the task's tokens is Locus's estimate: a provider sent replies without usage (#858). */
    @Test
    fun budgetEstimatedTokens() = snap("sheet-budget-estimated-tokens", heightDp = 1150) {
        val own = TaskBudget(tokens = 200_000, minutes = 20)
        val controls = Fx.controls.copy(defaultBudget = TaskBudget(tokens = 500_000), disabledTools = TaskBudget.withOverride(emptySet(), own))
        BudgetSheet(
            controls, onSet = {}, onDismiss = {},
            meter = BudgetMeter(tokens = 38_000, tokenLimit = 200_000, costUsd = null, costLimit = null, elapsedMs = 252_000, timeLimitMs = 1_200_000, estimatedTokens = 12_000),
        )
    }

    @Test
    fun tools() = snap("sheet-tools", heightDp = 1250) {
        ToolsSheet(Fx.controls.copy(disabledTools = setOf(dev.locus.core.model.ToolGroup.EMAIL.key, dev.locus.core.model.ToolGroup.connectorKey("linear"))), Fx.connectors, onSetEnabled = { _, _ -> }, onDismiss = {})
    }

    @Test
    fun toolsChatOnly() = snap("sheet-tools-chat-only", heightDp = 600) {
        ToolsSheet(Fx.controls.copy(chatOnly = true, empty = false), Fx.connectors, onSetEnabled = { _, _ -> }, onDismiss = {})
    }

    @Test
    fun toolsChatOnlyEmpty() = snap("sheet-tools-chat-only-empty", heightDp = 600) {
        ToolsSheet(Fx.controls.copy(chatOnly = true), Fx.connectors, onSetEnabled = { _, _ -> }, onDismiss = {})
    }

    /** Home: the next chat will be temporary; the bar says so and the placeholder too. */
    @Test
    fun composerHomeTemporary() = snap("composer-home-temporary", heightDp = 300) {
        LocusComposer(
            text = "", onTextChange = {}, settings = Fx.settings.copy(controls = Fx.settings.controls.copy(temporary = true)),
            actions = ComposerActions(setTemporary = {}), sheet = null, onSheet = {}, onSend = {},
            placeholder = "Ask in a temporary chat", imeSend = true,
        )
    }

    /** Home's + sheet: the Temporary chat switch, first in the switches. */
    @Test
    fun moreSheetHome() = snap("sheet-more-home", heightDp = 1300) {
        LocusComposer(
            text = "", onTextChange = {}, settings = Fx.settings,
            actions = ComposerActions(setTemporary = {}), sheet = ControlSheet.More, onSheet = {}, onSend = {}, imeSend = true,
        )
    }

    /** What a temporary chat means, shown the first time the switch is turned on (and from the bar's pill). */
    @Test
    fun temporaryHome() = snap("sheet-temporary-home", heightDp = 1000) { TemporarySheet(onDismiss = {}, onTurnOff = {}) }

    /** The same from a chat's Temporary chip: it only explains. */
    @Test
    fun temporaryChat() = snap("sheet-temporary-chat", heightDp = 900) { TemporarySheet(onDismiss = {}) }

    /** The composer of a chat-only chat: the tools button says there are none. */
    @Test
    fun composerChatOnly() = snap("composer-chat-only", heightDp = 300) {
        LocusComposer(
            text = "", onTextChange = {}, settings = onPhone(Fx.controls.copy(model = SMALL_MODEL, chatOnly = true, empty = false)),
            actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
        )
    }

    /** A chat on an imported GGUF model: the model pill shows its name ("Qwen3.5 2B"), not "gguf". */
    @Test
    fun composerOnPhone() = snap("composer-on-phone", heightDp = 300) {
        val model = "gguf:qwen3.5-2b-q4_k_m"
        val settings = onPhone(Fx.controls.copy(model = model, modelOverridden = true))
        LocusComposer(
            text = "", onTextChange = {},
            settings = settings.copy(controls = settings.controls.copy(modelName = modelDisplayName(phone, model, settings.picker.lists))),
            actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
        )
    }

    /**
     * A GGUF model its provider's list doesn't name (yet): the pill tidies the id ("Llama 3.2 3B instruct"),
     * and at 200% the long name ends in an ellipsis on one line, the pill growing taller rather than clipping.
     */
    @Test
    fun composerOnPhoneLongName() = snap("composer-on-phone-long-name", heightDp = 300) {
        LocusComposer(
            text = "", onTextChange = {}, settings = onPhone(Fx.controls.copy(model = "gguf:llama-3.2-3b-instruct-uncensored-q4_k_m", modelOverridden = true)),
            actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
        )
    }

    private val phone = chatProvider(
        dev.locus.core.model.ProviderConfig("p", "On this phone", dev.locus.core.model.ApiFormat.ON_DEVICE, "", SMALL_MODEL, requiresKey = false),
    )

    /** The composer's settings for a chat on the phone's provider, with a small model, a larger one and a template without tools. */
    private fun onPhone(controls: ChatControls) = Fx.settings.copy(
        provider = phone,
        providers = listOf(phone, Fx.anthropic),
        controls = controls,
        picker = Fx.picker.copy(
            lists = Fx.lists + (
                "p" to dev.locus.core.data.repository.ModelList.Loaded(
                    listOf(
                        RemoteModel(SMALL_MODEL, "Qwen3.5 0.8B", contextWindow = 16_384, tools = false, detail = "Q4_K_M · 0.5 GB · llama.cpp"),
                        RemoteModel("gguf:qwen3.5-2b-q4_k_m", "Qwen3.5 2B", contextWindow = 16_384, tools = true, detail = "Q4_K_M · 1.3 GB · llama.cpp"),
                        RemoteModel("gguf:gemma-3-1b-it-q8_0", "Gemma 3 1B", contextWindow = 16_384, tools = false, detail = "Q8_0 · 1.1 GB · llama.cpp"),
                    ),
                )
                ),
            favorites = emptyList(),
            recents = emptyList(),
        ),
    )

    /** The + sheet, opened from the composer (the only way in: it's private to the composer). */
    @Test
    fun more() = snap("sheet-more", heightDp = 1100) {
        LocusComposer(
            text = "", onTextChange = {}, settings = Fx.settings,
            actions = ComposerActions(onCompact = {}, onWorkflows = {}, onVoiceMode = {}),
            sheet = ControlSheet.More, onSheet = {}, onSend = {}, canCompact = true,
        )
    }

    // Move a draft to another chat (docs/design/move-draft.md).

    private val moveTargets = listOf(
        DraftTarget("c1", "Raised beds: soil mix and spacing", redacted = false, project = "garden-app", hasDraft = false),
        DraftTarget("c2", "", redacted = true, project = null, hasDraft = false),
        DraftTarget("c3", "Quarterly VAT return checklist", redacted = false, project = "Taxes 2026", hasDraft = true),
        DraftTarget("c4", "Trip to Lisbon in March", redacted = false, project = null, hasDraft = false),
        DraftTarget("c5", "", redacted = false, project = null, hasDraft = false),
    )

    /** The + sheet with a draft in the box: Move draft to… under the attachment rows. */
    @Test
    fun moreWithDraft() = snap("sheet-more-move-draft", heightDp = 1200) {
        LocusComposer(
            text = "Compare these two soil mixes for the raised beds", onTextChange = {}, settings = Fx.settings,
            actions = ComposerActions(onCompact = {}, onWorkflows = {}, moveDraft = DraftMoveActions(kotlinx.coroutines.flow.flowOf(moveTargets)) {}),
            sheet = ControlSheet.More, onSheet = {}, onSend = {}, canCompact = true,
        )
    }

    @Test
    fun moveDraft() = snap("sheet-move-draft", heightDp = 1300) { MoveDraftSheetContent(moveTargets, onPick = {}, onDismiss = {}) }

    @Test
    fun moveDraftLoading() = snap("sheet-move-draft-loading", heightDp = 600) { MoveDraftSheetContent(null, onPick = {}, onDismiss = {}) }

    @Test
    fun moveDraftNone() = snap("sheet-move-draft-none", heightDp = 600) { MoveDraftSheetContent(emptyList(), onPick = {}, onDismiss = {}) }

    /** Searching: chats whose title or project matches, under "Matching chats"; the locked one doesn't match. */
    @Test
    fun moveDraftSearch() = snap("sheet-move-draft-search", heightDp = 900) {
        MoveDraftSheetContent(moveTargets, onPick = {}, onDismiss = {}, initialQuery = "tax")
    }

    @Test
    fun moveDraftNoMatch() = snap("sheet-move-draft-no-match", heightDp = 700) {
        MoveDraftSheetContent(moveTargets, onPick = {}, onDismiss = {}, initialQuery = "invoice")
    }

    // Saved prompts in the composer (docs/design/saved-prompts.md).

    private val savedPrompts = listOf(
        dev.locus.core.model.SavedPrompt("a", "Translate", "Translate into {{field:Language|Spanish}}, keeping the tone:\n\n{{selection}}"),
        dev.locus.core.model.SavedPrompt("b", "Daily standup", "Write my standup for {{date}} from these notes:\n{{clipboard}}"),
        dev.locus.core.model.SavedPrompt("c", "Bug report", "Turn this into a bug report with steps to reproduce."),
    )

    private fun prompts(list: List<dev.locus.core.model.SavedPrompt> = savedPrompts) =
        ComposerPrompts(list, pick = { _, _, _ -> }, open = {}, insertion = null, consumed = {})

    /** `/` in a chat's empty box: the saved prompts, then `/btw`. */
    @Test
    fun composerSlash() = snap("composer-slash", heightDp = 700) {
        LocusComposer(
            text = "/", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
            onAsideChange = {}, prompts = prompts(),
        )
    }

    /** `/b`: the prompts whose name has a word starting with it, and `/btw`. */
    @Test
    fun composerSlashFiltered() = snap("composer-slash-filtered", heightDp = 500) {
        LocusComposer(
            text = "/b", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
            onAsideChange = {}, prompts = prompts(),
        )
    }

    /** Home with no prompts saved: a bare `/` offers to make one. */
    @Test
    fun composerSlashNone() = snap("composer-slash-none", heightDp = 400) {
        LocusComposer(
            text = "/", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
            imeSend = true, prompts = prompts(emptyList()),
        )
    }

    /** `/` in a project chat with changes: the saved prompts and `/btw`, then the built-in commands (the list scrolls). */
    @Test
    fun composerSlashCommands() = snap("composer-slash-commands", heightDp = 800) {
        LocusComposer(
            text = "/", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
            onAsideChange = {}, prompts = prompts(), commands = ComposerCommands(SlashCommand.entries.toList()) {},
        )
    }

    /** `/re`: no prompt matches, so only the commands that start with it. */
    @Test
    fun composerSlashCommandsFiltered() = snap("composer-slash-commands-filtered", heightDp = 500) {
        LocusComposer(
            text = "/re", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
            onAsideChange = {}, prompts = prompts(), commands = ComposerCommands(SlashCommand.entries.toList()) {},
        )
    }

    /** A file attached and two more (a paste of pictures) still being copied in: a spinner chip until their own chips come. */
    @Test
    fun composerAttaching() = snap("composer-attaching", heightDp = 160) {
        // The composer sits on the screen's Surface, which gives its text the theme's ink.
        androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.background) { Column(Modifier.padding(16.dp).fillMaxWidth().then(Modifier.floatingSurface())) {
            ComposerPending(
                listOf(Part.Attachment("watering-plan.pdf", "application/pdf", "/nonexistent/watering-plan.pdf", "inbox/watering-plan.pdf", 182_000)),
                picked = null, actions = ComposerActions(), importing = 2,
            )
        } }
    }

    /** `@retry` in a project chat: the best-matching files, each with its path. */
    @Test
    fun composerMention() = snap("composer-mention", heightDp = 600) {
        val found = MentionState.Found(listOf("src/checkout/retry.ts", "src/checkout/retry.test.ts", "docs/retry-notes.md", "scripts/retry_failed.py"))
        LocusComposer(
            text = "Why does @retry", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
            prompts = prompts(), mentions = ComposerMentions(found, inProject = true) {},
        )
    }

    /** `@` with nothing to offer: no match in a folder too big to search whole, an empty project, the first listing, a failure. */
    @Test
    fun composerMentionStates() = snap("composer-mention-states", heightDp = 900) {
        androidx.compose.foundation.layout.Column {
            listOf(MentionState.NoMatch(capped = true), MentionState.NoFiles, MentionState.Loading, MentionState.Failed).forEach { state ->
                MentionSuggestions(state, inProject = true) {}
            }
        }
    }

    /** The + sheet with saved prompts offered: Insert a prompt, beside Run a workflow. */
    @Test
    fun morePrompts() = snap("sheet-more-prompts", heightDp = 1200) {
        LocusComposer(
            text = "", onTextChange = {}, settings = Fx.settings,
            actions = ComposerActions(onCompact = {}, onWorkflows = {}, onVoiceMode = {}),
            sheet = ControlSheet.More, onSheet = {}, onSend = {}, canCompact = true, prompts = prompts(),
        )
    }

    // What was sent, failure details.

    @Test
    fun sent() = snap("sheet-what-was-sent", heightDp = 1400) {
        WhatWasSentSheet(SentState.Ready(sentView), onDismiss = {})
    }

    /** The Cost row, priced as the model a router chose; then prices off, which is a link under the card instead (#901). */
    @Test
    fun sentCost() = snap("sheet-what-was-sent-cost", heightDp = 1400) {
        WhatWasSentSheet(SentState.Ready(routedView.copy(cost = SentView.Cost.Known(0.087))), onDismiss = {})
    }

    @Test
    fun sentCostFloor() = snap("sheet-what-was-sent-cost-floor", heightDp = 1400) {
        WhatWasSentSheet(SentState.Ready(routedView.copy(cost = SentView.Cost.Known(0.087, atLeast = true))), onDismiss = {})
    }

    @Test
    fun sentCostCharged() = snap("sheet-what-was-sent-cost-charged", heightDp = 1400) {
        WhatWasSentSheet(SentState.Ready(routedView.copy(cost = SentView.Cost.Known(0.087, charged = true))), onDismiss = {})
    }

    @Test
    fun sentCostOff() = snap("sheet-what-was-sent-cost-off", heightDp = 1400) {
        WhatWasSentSheet(SentState.Ready(routedView.copy(cost = SentView.Cost.PricesOff)), onDismiss = {})
    }

    @Test
    fun sentCostNoPrice() = snap("sheet-what-was-sent-cost-no-price", heightDp = 1400) {
        WhatWasSentSheet(SentState.Ready(routedView.copy(cost = SentView.Cost.NoPrice("stealth/new-model-1"))), onDismiss = {})
    }

    private val routedView get() = sentView.copy(
        format = ApiFormat.OPENAI_CHAT, provider = "OpenRouter", model = "openrouter/auto", host = "openrouter.ai",
        params = listOf("model" to "openrouter/auto", "stream" to "true"),
        reportedUsage = dev.locus.core.model.TokenUsage(18_412, 900, cacheRead = 12_000),
    )

    /** On the phone: the model by its name in the subtitle and the rows, never by its gguf: id. */
    @Test
    fun sentOnPhone() = snap("sheet-what-was-sent-on-phone", heightDp = 1400) {
        WhatWasSentSheet(
            SentState.Ready(sentView.copy(format = ApiFormat.ON_DEVICE, provider = "On this phone", model = SMALL_MODEL, host = null, params = emptyList(), json = "[]")),
            onDismiss = {},
        )
    }

    @Test
    fun sentCleared() = snap("sheet-what-was-sent-cleared", heightDp = 1400) {
        WhatWasSentSheet(
            SentState.Ready(
                sentView.copy(
                    // Chat Completions: clearing never applies to Anthropic, OpenAI Responses or ChatGPT (ColdClearing.policyFor).
                    format = ApiFormat.OPENAI_CHAT, provider = "OpenRouter", model = "deepseek/deepseek-chat", host = "openrouter.ai",
                    params = listOf("model" to "deepseek/deepseek-chat", "stream" to "true"),
                    messages = listOf(
                        SentMessage("tool", listOf(SentBlock.ToolResult("call_01", "[Earlier result cleared: 48,210 characters. Run the tool again if you need it.]", isError = false))),
                    ) + sentView.messages,
                    cleared = dev.locus.core.agent.ColdClearing.Cleared(12, 48_210),
                ),
            ),
            onDismiss = {},
        )
    }

    @Test
    fun sentMissing() = snap("sheet-what-was-sent-missing", heightDp = 500) {
        WhatWasSentSheet(SentState.Missing, onDismiss = {})
    }

    @Test
    fun failure() = snap("sheet-failure-details", heightDp = 1000) {
        FailureDetailsSheet(
            RunFailure(
                provider = "ChatGPT", model = "gpt-6.1-sol", httpStatus = null, errorCode = null, requestId = "req_8f2c41d0e9", responseId = "resp_68f1a2",
                at = Fx.T0, rawBody = """{"type":"response.failed","response":{"id":"resp_68f1a2","status":"failed","error":null}}""",
                kind = LlmFailure.TRANSIENT, occurrences = 2, cause = LikelyCause.TRANSIENT,
            ),
            "ChatGPT ended the response with an error and gave no reason (request id req_8f2c41d0e9).",
            onDismiss = {},
        )
    }

    /** A failure on an imported GGUF model: named "Qwen3.5 0.8B"; only Copy carries the gguf: id, for a bug report. */
    @Test
    fun failureOnPhone() = snap("sheet-failure-details-on-phone", heightDp = 1000) {
        FailureDetailsSheet(
            RunFailure(
                provider = "On this phone", model = SMALL_MODEL, httpStatus = null, errorCode = null, requestId = null, responseId = null,
                at = Fx.T0, rawBody = null, kind = LlmFailure.TRANSIENT, occurrences = 1, cause = LikelyCause.TRANSIENT,
            ),
            "The model stopped before it finished its reply.",
            onDismiss = {},
        )
    }

    @Test
    fun failureRateLimit() = snap("sheet-failure-details-429", heightDp = 1050) {
        FailureDetailsSheet(
            RunFailure(
                provider = "Anthropic", model = "claude-opus-5-5", httpStatus = 429, errorCode = "rate_limit_error", requestId = "req_011CU7xR2", responseId = null,
                at = Fx.T0, rawBody = """{"type":"error","error":{"type":"rate_limit_error","message":"Number of request tokens has exceeded your per-minute rate limit"}}""",
                kind = LlmFailure.RATE_LIMIT, occurrences = 1, cause = LikelyCause.TRANSIENT,
            ),
            // What the chat shows for it: the provider's own words after the status (ProviderErrorText).
            dev.locus.core.llm.ProviderErrorText.message(
                "Anthropic", 429, """{"type":"error","error":{"type":"rate_limit_error","message":"Number of request tokens has exceeded your per-minute rate limit"}}""",
            ),
            onDismiss = {},
        )
    }

    // The receipt and the send warnings.

    @Test
    fun receipt() = snap("sheet-receipt", heightDp = 900) {
        ReceiptSheet(Fx.receipts.first(), ReceiptActions(saveWorkflow = {}), onDismiss = {})
    }

    /** A task on an imported GGUF model: the receipt's Models row names it, never by its gguf: id. */
    @Test
    fun receiptOnPhone() = snap("sheet-receipt-on-phone", heightDp = 900) {
        ReceiptSheet(Fx.receipts.first().copy(models = listOf(dev.locus.core.model.ReceiptModel(SMALL_MODEL))), ReceiptActions(saveWorkflow = {}), onDismiss = {})
    }

    @Test
    fun sendWarning() = snap("sheet-send-warning", heightDp = 600) {
        SendWarningDialog(
            SendWarning("deepseek-v4", dev.locus.core.llm.Fit(listOf(dev.locus.core.llm.Need.VISION), emptyList()), ModelRef("a", "claude-sonnet-5-5"), "Claude Sonnet 5.5", text = "What plant is this?"),
            onSwitch = {}, onSendAnyway = {}, onCancel = {},
        )
    }

    @Test
    fun heatHold() = snap("sheet-heat-hold", heightDp = 700) {
        HeatHoldSheet(HeatHold(LocalWarning(PauseReason.HOT, ThermalLevel.CRITICAL, fewerThreads = true), "Summarise this PDF"), onLight = {}, onSendAnyway = {}, onNotNow = {})
    }

    @Test
    fun heatHoldBattery() = snap("sheet-heat-hold-battery", heightDp = 600) {
        HeatHoldSheet(HeatHold(LocalWarning(PauseReason.POWER_SAVE, ThermalLevel.NONE, fewerThreads = false), "Summarise this PDF"), onLight = {}, onSendAnyway = {}, onNotNow = {})
    }

    // Projects and remote machines.

    @Test
    fun projectCurrent() = snap("sheet-project-current", heightDp = 700) {
        ChatProjectSheet(ChatProjectInfo(garden, listOf(garden, portfolio, taxes)), empty = false, onDismiss = {}, onOpenProject = {}, onMove = {}, onContinueIn = {})
    }

    @Test
    fun projectEmptyChat() = snap("sheet-project-move", heightDp = 800) {
        ChatProjectSheet(ChatProjectInfo(garden, listOf(garden, portfolio, taxes)), empty = true, onDismiss = {}, onOpenProject = {}, onMove = {}, onContinueIn = {})
    }

    @Test
    fun projectNone() = snap("sheet-project-none", heightDp = 700) {
        ChatProjectSheet(ChatProjectInfo(null, listOf(garden, portfolio, taxes)), empty = false, onDismiss = {}, onOpenProject = {}, onMove = {}, onContinueIn = {})
    }

    @Test
    fun chatRemote() = snap("sheet-chat-remote", heightDp = 600) {
        ChatRemoteSheet(ChatRemoteInfo("p1", UiText.Plain("build-server"), "~/locus/garden-app", RemoteActivity.RUNNING), onDismiss = {}, onOpenProject = {})
    }

    private val hosts = listOf(RemoteHostRow("h1", "build-server", "basanta@192.168.1.40"), RemoteHostRow("h2", "mac-mini", "basanta@mac-mini.local"))

    @Test
    fun remoteChoose() = snap("sheet-remote-choose", heightDp = 700) {
        RemoteBackendSheet(RemoteSheetStep.Choose, currentAlias = UiText.Plain("build-server"), hosts = hosts, onDismiss = {}, onChoosePhone = {}, onChooseHost = {}, onFolder = {}, onPreview = {}, onLink = {}, onUnlink = {})
    }

    @Test
    fun remoteChooseNoHosts() = snap("sheet-remote-choose-empty", heightDp = 700) {
        RemoteBackendSheet(RemoteSheetStep.Choose, currentAlias = null, hosts = emptyList(), onDismiss = {}, onChoosePhone = {}, onChooseHost = {}, onFolder = {}, onPreview = {}, onLink = {}, onUnlink = {})
    }

    @Test
    fun remoteFolder() = snap("sheet-remote-folder", heightDp = 800) {
        RemoteBackendSheet(
            RemoteSheetStep.Folder("h1", "build-server", "~/locus/garden-app", loading = false, error = UiText.Plain("~/locus is not writable by basanta."), notWritable = true),
            currentAlias = null, hosts = hosts, onDismiss = {}, onChoosePhone = {}, onChooseHost = {}, onFolder = {}, onPreview = {}, onLink = {}, onUnlink = {},
        )
    }

    @Test
    fun remotePreview() = snap("sheet-remote-preview", heightDp = 900) {
        val preview = LinkPreview(
            alias = "build-server",
            folder = "/home/basanta/locus/garden-app",
            folderExists = false,
            upload = listOf("package.json", "tsconfig.json", "src/index.ts", "src/checkout/payment.ts", "src/checkout/refund.ts", "src/checkout/retry.ts", "src/api/plants.ts"),
            uploadBytes = 1_842_000,
            download = emptyList(),
            secrets = listOf(".env", ".env.production"),
            stays = listOf(".git/", "node_modules/", "dist/"),
            tooLarge = emptyList(),
        )
        RemoteBackendSheet(RemoteSheetStep.Preview("h1", preview), currentAlias = null, hosts = hosts, onDismiss = {}, onChoosePhone = {}, onChooseHost = {}, onFolder = {}, onPreview = {}, onLink = {}, onUnlink = {})
    }

    @Test
    fun remoteLinking() = snap("sheet-remote-linking", heightDp = 400) {
        RemoteBackendSheet(RemoteSheetStep.Linking("build-server", 128, 311), currentAlias = null, hosts = hosts, onDismiss = {}, onChoosePhone = {}, onChooseHost = {}, onFolder = {}, onPreview = {}, onLink = {}, onUnlink = {})
    }

    @Test
    fun remoteUnlink() = snap("sheet-remote-unlink", heightDp = 500) {
        RemoteBackendSheet(RemoteSheetStep.Unlink(UiText.Plain("build-server")), currentAlias = UiText.Plain("build-server"), hosts = hosts, onDismiss = {}, onChoosePhone = {}, onChooseHost = {}, onFolder = {}, onPreview = {}, onLink = {}, onUnlink = {})
    }

    // The composer on its own, and the chat's smaller cards.

    @Test
    fun composer() = snap("composer-states", heightDp = 640) {
        OnScreen {
            LocusComposer(text = "", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(onVoiceMode = {}), sheet = null, onSheet = {}, onSend = {})
            LocusComposer(
                text = "Also update the README", onTextChange = {}, settings = Fx.settings.copy(controls = Fx.controls.copy(planMode = true, effort = Effort.LOW, effortOverridden = true)),
                actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {}, running = true,
                attachments = listOf(Part.Attachment("receipt-march.pdf", "application/pdf", "/nonexistent/receipt-march.pdf", "inbox/receipt-march.pdf", 182_000)),
                dock = { ChecklistStrip(Fx.runningTodos) },
            )
            LocusComposer(text = "", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {}, answering = true, placeholder = "Answer Locus")
        }
    }

    /**
     * More of the bar: a read-only chat with two tools off, changed thinking and the live panel toggles; the
     * Aside switch on with a question typed; a running task with nothing typed (Stop, the model as its badge);
     * a composer that can't be used yet.
     */
    @Test
    fun composerBar() = snap("composer-bar-states", heightDp = 900) {
        OnScreen {
            LocusComposer(
                text = "", onTextChange = {},
                settings = Fx.settings.copy(
                    controls = Fx.controls.copy(disabledTools = setOfNotNull(dev.locus.core.model.ChatMode.READ_ONLY.key, "run_command", "send_email"), effort = Effort.LOW, effortOverridden = true),
                ),
                actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
                panels = listOf(
                    ComposerPanel(dev.locus.core.designsystem.LocusIcons.Terminal, "Terminal", open = true, live = true, onToggle = {}),
                    ComposerPanel(dev.locus.core.designsystem.LocusIcons.Globe, "Browser", open = false, live = false, onToggle = {}),
                ),
            )
            LocusComposer(
                text = "Is the cache warm yet?", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
                aside = true, onAsideChange = {},
            )
            LocusComposer(
                text = "", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
                running = true, onAsideChange = {},
            )
            LocusComposer(
                text = "Summarise the release notes", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
                enabled = false,
            )
        }
    }

    /** A long message: the box grows to six lines and scrolls the rest; an element picked in the browser and a file wait with it. */
    @Test
    fun composerLongText() = snap("composer-long-text", heightDp = 600) {
        OnScreen {
            LocusComposer(
                text = (1..10).joinToString("\n") { "Line $it of a long message about the checkout retry logic and its tests." },
                onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
                picked = "Button \"Pay now\"",
                attachments = listOf(Part.Attachment("receipt-march.pdf", "application/pdf", "/nonexistent/receipt-march.pdf", "inbox/receipt-march.pdf", 182_000)),
            )
        }
    }

    @Test
    fun cards() = snap("chat-cards", heightDp = 1400) {
        // On the screen's background, as in the chat (without it the dark variant drew dark text on white).
        OnScreen {
            ChangesCard(Fx.finished.filterIsInstance<ChatItem.Changes>().single(), ChangeActions())
            Fx.finished.firstNotNullOfOrNull { (it as? ChatItem.Receipt) }?.let { RunResultItem(it.copy(attached = false), ReceiptActions(), settled = true) }
            ChatFilesGroup(
                listOf(
                    ChatItem.SentFile(
                        "f1", "garden-app/dist/report.pdf", "The test report, as asked",
                        SentFileInfo("report.pdf", 248_000, "/nonexistent/report.pdf", "application/pdf", "garden-app/dist/report.pdf"),
                    ).asChatFile(),
                ),
                "report",
            )
            ChatFilesGroup(listOf(ChatItem.SentFile("f2", "notes/old-plan.md", null, null).asChatFile()), "old-plan")
            ThoughtRow(ChatItem.Thought("th1", "The failing assertion compares cents to euros; the mock returns 1999 but the test expects 19.99.", 8_200, inSteps = false))
            PausedChip(PauseReason.POWER_SAVE, onRunAnyway = {})
            RemoteChip(ChatRemoteInfo("p1", UiText.Plain("build-server"), "~/locus/garden-app", RemoteActivity.SYNCING), onClick = {})
            ProjectChip("garden-app", onClick = {})
        }
    }

    private val sentView = SentView(
        format = ApiFormat.ANTHROPIC_MESSAGES,
        provider = "Anthropic",
        model = "claude-opus-5-5",
        host = "api.anthropic.com",
        params = listOf("model" to "claude-opus-5-5", "max_tokens" to "64000", "stream" to "true", "output_config.effort" to "high"),
        system = "You are Locus, an agent on the user's Android phone. You work in a Linux workspace at /workspace…",
        tools = listOf(
            SentTool("read_file", "Read a text file from the workspace.", """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""),
            SentTool("run_command", "Run a shell command in the Linux workspace.", """{"type":"object","properties":{"command":{"type":"string"}}}"""),
            SentTool("edit_file", "Replace exact text in a file.", """{"type":"object"}"""),
        ),
        messages = listOf(
            SentMessage("user", listOf(SentBlock.Text("The checkout tests in garden-app fail since the Stripe SDK bump. Fix them."))),
            SentMessage("assistant", listOf(SentBlock.Text("Let me look at the failing tests first."), SentBlock.ToolCall("run_command", "toolu_01", """{"command":"npm test"}"""))),
            SentMessage("user", listOf(SentBlock.ToolResult("toolu_01", "Exit code 1 (14.2 s).\nTests: 3 failed, 41 passed", isError = true), SentBlock.Attachment("[image, 1.2 MB]"))),
        ),
        estimate = SentView.Estimate(system = 3_200, tools = 5_400, messages = 9_800),
        reportedInputTokens = 18_412,
        json = """{"model":"claude-opus-5-5","max_tokens":64000}""",
    )
}
