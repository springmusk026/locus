package dev.locus.feature.analytics.limits

import dev.locus.core.data.acp.AgentQuota
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.AgentSpend
import dev.locus.core.data.acp.QuotaProblem
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.data.repository.CostEstimate
import dev.locus.core.data.usage.AgentLimitsRow
import dev.locus.core.data.usage.BalanceProblem
import dev.locus.core.data.usage.BalanceSource
import dev.locus.core.data.usage.BalanceState
import dev.locus.core.data.usage.BalanceView
import dev.locus.core.data.usage.CapPeriod
import dev.locus.core.data.usage.LimitHit
import dev.locus.core.data.usage.Money
import dev.locus.core.data.usage.ProviderBalance
import dev.locus.core.data.usage.ProviderLimitsRow
import dev.locus.core.data.usage.UsageLimitsReport
import dev.locus.core.data.usage.limitHeadline
import dev.locus.core.llm.LimitCounter
import dev.locus.core.llm.RateLimitReading
import dev.locus.core.model.ApiFormat
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.UtcRule
import org.junit.Test

/** Usage & limits: loading, empty, every provider and agent state, refreshing (docs/design/usage-limits.md). */
class UsageLimitsScreenshots : ScreenshotTest() {
    @get:org.junit.Rule
    val utc = UtcRule()

    private val now = 1_793_000_000_000L
    private val min = 60_000L
    private val hour = 60 * min
    private val day = 24 * hour

    private val openRouter = ProviderLimitsRow(
        "or", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1",
        spend = CostEstimate(4.12, priced = 38), tokens = 301_000, requests = 38,
        balance = BalanceView.Known(
            BalanceSource.OPENROUTER,
            BalanceState(
                ProviderBalance(
                    left = listOf(Money(1.80, "USD")), cap = Money(10.0, "USD"), capPeriod = CapPeriod.WEEKLY, capResetsAt = now + 3 * day,
                    spentThisMonth = Money(23.46, "USD"), freeRequestsUsed = 12, freeRequestsLimit = 50, asOf = now - 2 * min,
                ),
                checkedAt = now - 2 * min,
            ),
        ),
    )
    private val anthropic = ProviderLimitsRow(
        "an", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com",
        spend = CostEstimate(12.9, priced = 96, unpriced = 2), tokens = 912_000, requests = 98,
        rateLimits = RateLimitReading(
            requests = LimitCounter(4_000, 3_996, now + 20_000), inputTokens = LimitCounter(2_000_000, 1_940_000, now + 5_000),
            outputTokens = LimitCounter(400_000, 398_000, now + 5_000), at = now - 6 * min,
        ),
    )
    private val deepSeek = ProviderLimitsRow(
        "ds", "DeepSeek", ApiFormat.OPENAI_CHAT, "https://api.deepseek.com",
        balance = BalanceView.Known(
            BalanceSource.DEEPSEEK,
            BalanceState(ProviderBalance(left = listOf(Money(110.0, "CNY")), asOf = now - 3 * hour), problem = BalanceProblem.OFFLINE, checkedAt = now - min),
        ),
    )
    private val moonshot = ProviderLimitsRow("ms", "Moonshot", ApiFormat.OPENAI_CHAT, "https://api.moonshot.ai/v1", balance = BalanceView.Known(BalanceSource.MOONSHOT, BalanceState(checking = true)))
    private val chatGpt = ProviderLimitsRow(
        "cg", "ChatGPT (your plan)", ApiFormat.CHATGPT, "https://api.openai.com/v1", tokens = 2_400_000, requests = 140,
        hit = LimitHit(now - 40 * min, now + 3 * hour),
    )
    private val claude = AgentLimitsRow(
        "claude-acp", "Claude Code", QuotaSupport.AFTER_TURN,
        AgentQuotaState(
            AgentQuota(
                listOf(
                    QuotaWindow(QuotaWindow.Kind.FIVE_HOUR, used = 0.42, resetsAt = now + 2 * hour),
                    QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 0.88, resetsAt = now + 4 * day, warning = true),
                ),
                asOf = now - 20 * min, source = AgentQuota.Source.CLAUDE_TURN,
            ),
        ),
        spend = listOf(AgentSpend("claude-acp", "USD", 3.41, 12)),
    )
    private val codex = AgentLimitsRow("codex-acp", "Codex", QuotaSupport.PROBE, AgentQuotaState(problem = QuotaProblem.SIGNED_OUT, checkedAt = now - min))
    private val antigravity = AgentLimitsRow("antigravity-acp", "Antigravity", QuotaSupport.TERMINAL, spend = listOf(AgentSpend("antigravity-acp", null, 0.0, 0)))

    private fun state(providers: List<ProviderLimitsRow>, agents: List<AgentLimitsRow>) =
        UsageLimitsUiState(UsageLimitsReport(providers, agents, pricesOn = true), limitHeadline(providers, agents, now), now)

    private fun screen(state: UsageLimitsUiState) = @androidx.compose.runtime.Composable {
        UsageLimitsScreen(state, onBack = {}, onRefresh = {}, onOpenInsights = {})
    }

    @Test fun full() = snap("usage-limits", heightDp = 2900, variants = dev.locus.core.screenshot.Variant.look + dev.locus.core.screenshot.Variant.wide, content = screen(state(listOf(anthropic, openRouter, chatGpt, deepSeek, moonshot), listOf(claude, codex, antigravity))))

    /** A provider that needs nothing read yet, and the plan alone. */
    @Test fun plan() = snap("usage-limits-plan", content = screen(state(listOf(chatGpt.copy(hit = null)), emptyList())))

    /** A key's cap is the closest: the button leads to the models. */
    @Test fun keyCap() = snap("usage-limits-key", content = screen(state(listOf(openRouter), emptyList())))

    /** Opened from a chat: its provider first, then the rest. */
    @Test fun fromChat() = snap("usage-limits-from-chat", heightDp = 1500) {
        UsageLimitsScreen(state(listOf(anthropic, openRouter), listOf(claude)), onBack = {}, onRefresh = {}, onOpenInsights = {}, firstProvider = "or")
    }

    /** For a coding agent's chat: the agent's plan first. */
    @Test fun fromAgentChat() = snap("usage-limits-from-agent-chat", heightDp = 1500) {
        UsageLimitsScreen(state(listOf(openRouter), listOf(claude, codex)), onBack = {}, onRefresh = {}, onOpenInsights = {}, firstAgent = "codex-acp")
    }

    private fun agentChat(name: String, agent: AgentLimitsRow, host: String? = null) = snap(name, heightDp = 1200) {
        UsageLimitsScreen(state(listOf(openRouter), listOf(agent)), onBack = {}, onRefresh = {}, onOpenInsights = {}, firstAgent = agent.agentId, agentHost = host)
    }

    /** An agent with no plan of its own, and one that shares nothing: the page says so. */
    @Test fun fromOpenCodeChat() = agentChat("usage-limits-from-opencode-chat", AgentLimitsRow("opencode", "OpenCode", QuotaSupport.NONE))

    @Test fun fromCustomAgentChat() = agentChat("usage-limits-from-custom-agent-chat", AgentLimitsRow("custom-1", "Goose", QuotaSupport.NONE))

    /** The chat runs on a computer: this phone's plan is said to be this phone's; without one, that it isn't read there. */
    @Test fun fromAgentChatOnComputer() = agentChat("usage-limits-from-agent-chat-computer", claude, host = "mac-mini")

    @Test fun fromAgentChatOnComputerUnread() = agentChat("usage-limits-from-agent-chat-computer-unread", codex.copy(quota = null), host = "mac-mini")

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun arabic() = snap(
        "usage-limits-ar", heightDp = 2900,
        variants = listOf(dev.locus.core.screenshot.Variant.Light360, dev.locus.core.screenshot.Variant.Font200),
        content = screen(state(listOf(anthropic, openRouter, chatGpt), listOf(claude, codex))),
    )

    @Test fun empty() = snap("usage-limits-empty", content = screen(state(emptyList(), emptyList())))

    @Test fun loading() = snap("usage-limits-loading", content = screen(UsageLimitsUiState()))
}
