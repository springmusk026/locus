package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import dev.locus.core.agent.BudgetLimit
import dev.locus.core.agent.LikelyCause
import dev.locus.core.agent.RunFailure
import dev.locus.core.data.agent.BudgetPause
import dev.locus.core.data.agent.QueuedMessage
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.data.usage.Money
import dev.locus.core.llm.LlmFailure
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.ui.ProvideUsageLinks
import dev.locus.core.ui.UsageLinks
import dev.locus.core.ui.UsageTarget
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test

/** The links to Usage & limits in a chat (docs/design/usage-limits.md, "Ways in"), each in light, dark and 200% font. */
class UsageScreenshots : ScreenshotTest() {
    private val near = MutableStateFlow<LimitHeadline?>(LimitHeadline.Cap("Anthropic", Money(1.8, "USD"), Money(10.0, "USD"), null))
    private val links = UsageLinks({}, near, { near }, { _, _, _ -> "Anthropic · \$1.80 left of \$10.00 · resets Sat 9:05" })

    private fun shot(name: String, heightDp: Int = 900, content: @Composable () -> Unit) = snap(name, heightDp) { ProvideUsageLinks(links, content) }

    @Composable
    private fun Chat(run: RunState) = ChatScreen(
        state = Fx.state(Fx.conversation, run = run), onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
    )

    private val failure = RunFailure(
        provider = "Anthropic", model = "claude-opus-5-5", httpStatus = 402, errorCode = "billing_error", requestId = null, responseId = null,
        at = Fx.T0, rawBody = null, kind = LlmFailure.QUOTA, cause = LikelyCause.USAGE_LIMIT,
    )
    private val error = "Anthropic: your credit balance is too low to use the API (HTTP 402)."
    private val limited = RunState(error = error, failure = failure)

    @Test fun limitReached() = shot("usage-link-limit-reached") { Chat(limited) }

    @Test fun limitReachedQueued() = shot("usage-link-limit-queued") { Chat(limited.copy(queued = listOf(QueuedMessage("q1", "Then update the docs", createdAt = Fx.T0)))) }

    @Test fun budgetPause() = shot("usage-link-budget-pause") { Chat(RunState(running = true, budgetPause = BudgetPause(BudgetLimit.TOKENS, "Paused: reached the 200k-token budget for this task."))) }

    @Test fun details() = shot("usage-link-failure-details") { FailureDetailsSheet(failure, error, onDismiss = {}, usage = UsageTarget("a")) }

    @Test fun receipt() = shot("usage-link-receipt", heightDp = 1000) { ReceiptSheet(Fx.receipts.first(), ReceiptActions(saveWorkflow = {}, usage = UsageTarget("a")), onDismiss = {}) }

    /** `/` with no saved prompts: Context and Usage & limits, told apart by icon and words. */
    @Test fun command() = shot("usage-link-command", heightDp = 600) {
        LocusComposer(
            text = "/", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
            prompts = ComposerPrompts(emptyList(), pick = { _, _, _ -> }, open = {}, insertion = null, consumed = {}),
            commands = ComposerCommands(SlashCommands.available(CommandContext())) {},
        )
    }

    @Test fun modelPicker() = shot("usage-link-model-picker", heightDp = 1000) {
        ModelSheet(Fx.settings, onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onDismiss = {}, onEffort = {})
    }
}
