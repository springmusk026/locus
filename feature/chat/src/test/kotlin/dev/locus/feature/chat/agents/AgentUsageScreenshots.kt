package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import dev.locus.core.data.acp.AcpCommand
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentQuota
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalFailure
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalUsage
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.ui.ProvideUsageLinks
import dev.locus.core.ui.UsageLinks
import dev.locus.core.ui.UsageTarget
import kotlinx.coroutines.flow.flowOf
import org.junit.Test

/** The links to Usage & limits in a coding agent's chat (docs/design/usage-limits.md, "Ways in"), each in light, dark and 200% font. */
class AgentUsageScreenshots : ScreenshotTest() {
    private val now = 1_796_700_000_000L
    private val hour = 3_600_000L
    private val links = UsageLinks({}, flowOf(null), { flowOf(null) }, { _, _, _ -> "" })

    private fun shot(name: String, heightDp: Int = 900, content: @Composable () -> Unit) = snap(name, heightDp) { ProvideUsageLinks(links, content) }

    private fun header(id: String) = ExternalChatHeader("Add a dark mode", AgentCatalog.builtIn.first { it.id == id }, ExternalWhere.Phone("projects/garden-app"))

    @Composable
    private fun Chat(id: String, state: ExternalChatState, text: String = "") =
        ExternalChatScreen(header(id), true, state, emptyMap(), null, ExternalChatActions(), initialText = text, now = now)

    private fun failed(message: String) = ExternalChatState(
        phase = ExternalPhase.Ready,
        transcript = ExternalTranscript().user("Add a dark mode toggle", 0L).notice(ExternalItem.Notice.Kind.FAILED, message),
        failed = ExternalFailure(message, "Add a dark mode toggle", limit = true),
    )

    @Test fun limitReached() = shot("usage-link-agent-limit") {
        Chat("opencode", failed("Internal error: Free usage limit reached. Connect a provider or subscribe to OpenCode Go to keep going, or switch models."))
    }

    /** With the agent's own link too: three actions. */
    @Test fun limitReachedWithLink() = shot("usage-link-agent-limit-link") {
        Chat("kiro", failed("You've reached your monthly usage limit. See https://app.kiro.dev/account/usage to add credits."))
    }

    @Test fun command() = shot("usage-link-agent-command") { Chat("codex-acp", ExternalChatState(phase = ExternalPhase.Ready, commands = listOf(AcpCommand("review", "Review my changes"))), "/") }

    /** The agent has a `/usage` of its own: it stays first, and Locus's page is under `/limits`. */
    @Test fun commandTaken() = shot("usage-link-agent-command-taken") {
        Chat("kiro", ExternalChatState(phase = ExternalPhase.Ready, commands = listOf(AcpCommand("/usage", "Show billing and credits information"))), "/us")
    }

    private val claude = AgentQuota(
        listOf(QuotaWindow(QuotaWindow.Kind.FIVE_HOUR, used = 0.41, resetsAt = now + 2 * hour), QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 0.12, resetsAt = now + 120 * hour)),
        null, now - 25 * 60_000, AgentQuota.Source.CLAUDE_TURN,
    )

    @Test fun planSheet() = shot("usage-link-agent-plan-sheet", heightDp = 1200) {
        UsageSheet(
            "Claude", ExternalUsage(used = 53_000, size = 200_000, cost = 0.42, currency = "USD"), onDismiss = {},
            plan = UsagePlan(QuotaView.Known(QuotaSupport.AFTER_TURN, AgentQuotaState(claude)), now), limits = UsageTarget(agentId = "claude-acp"),
        )
    }
}
