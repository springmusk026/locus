package dev.locus.core.data.usage

import dev.locus.core.data.acp.AgentQuota
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.AgentSpend
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.data.repository.AnalyticsPeriod
import dev.locus.core.data.repository.AnalyticsReport
import dev.locus.core.data.repository.CostEstimate
import dev.locus.core.data.repository.CostReport
import dev.locus.core.data.repository.ModelCost
import dev.locus.core.data.repository.ModelUsage
import dev.locus.core.data.repository.TokenTotals
import dev.locus.core.data.repository.ToolStats
import dev.locus.core.llm.LimitCounter
import dev.locus.core.llm.RateLimitReading
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Usage & limits put together, and the one limit the widget shows (docs/design/usage-limits.md). */
class UsageLimitsTest {
    private val now = 1_793_000_000_000L
    private val hour = 3_600_000L

    private val anthropic = ProviderConfig("an", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude")
    private val openRouter = ProviderConfig("or", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "m")
    private val lan = ProviderConfig("lan", "Ollama", ApiFormat.OPENAI_CHAT, "http://192.168.1.10:11434/v1", "llama", requiresKey = false)
    private val phone = ProviderConfig("ph", "On this phone", ApiFormat.ON_DEVICE, "", "gemma", requiresKey = false)

    private fun month(models: List<ModelUsage>, costs: List<ModelCost>) = AnalyticsReport(
        period = AnalyticsPeriod.Month, from = 0, to = now, bucketDays = 1, buckets = emptyList(), tokens = TokenTotals(), requests = 0,
        replyMedianMs = null, replyP95Ms = null, models = models, tools = ToolStats(), chats = emptyList(), tasks = emptyList(), taskRuns = 0,
        cost = CostReport(pricesOn = true, models = costs),
    )

    private fun inputs(
        providers: List<ProviderConfig> = listOf(anthropic, openRouter, lan, phone),
        report: AnalyticsReport? = null,
        balances: Map<String, BalanceState> = emptyMap(),
        hits: Map<String, LimitHit> = emptyMap(),
        quotas: Map<String, AgentQuotaState> = emptyMap(),
        spend: List<AgentSpend> = emptyList(),
        rates: Map<String, RateLimitReading> = emptyMap(),
    ) = UsageLimitsInputs(providers, emptyList(), report, rates, hits, balances, quotas, spend)

    @Test
    fun `providers with their spend, most spent first, the phone and an unused LAN server left out`() {
        val report = month(
            listOf(
                ModelUsage("an", "Anthropic", "", "opus", false, ApiFormat.ANTHROPIC_MESSAGES, 900, 9),
                ModelUsage("an", "Anthropic", "", "haiku", false, ApiFormat.ANTHROPIC_MESSAGES, 100, 1),
                ModelUsage("or", "OpenRouter", "", "x", false, ApiFormat.OPENAI_CHAT, 50, 2),
            ),
            listOf(
                ModelCost("an", "Anthropic", "opus", CostEstimate(1.0, 9)),
                ModelCost("an", "Anthropic", "haiku", CostEstimate(0.5, 0, 1)),
                ModelCost("or", "OpenRouter", "x", CostEstimate(2.0, 2)),
            ),
        )
        val r = usageLimitsReport(inputs(report = report, rates = mapOf("an" to RateLimitReading(requests = LimitCounter(10, 9), at = now))))
        assertEquals(listOf("or", "an"), r.providers.map { it.providerId })
        val an = r.providers.single { it.providerId == "an" }
        assertEquals(CostEstimate(1.5, 9, 1), an.spend)
        assertEquals(1_000L, an.tokens)
        assertEquals(10, an.requests)
        assertEquals(BalanceView.Unsupported, an.balance)
        assertEquals(9L, an.rateLimits?.requests?.remaining)
        assertIs<BalanceView.Known>(r.providers.single { it.providerId == "or" }.balance)
        assertTrue(r.pricesOn)
        // A LAN server shows once it was used.
        val used = usageLimitsReport(inputs(report = month(listOf(ModelUsage("lan", "Ollama", "", "llama", false, ApiFormat.OPENAI_CHAT, 5, 1)), emptyList())))
        assertTrue(used.providers.any { it.providerId == "lan" })
    }

    @Test
    fun `agents with a reading or a cost, named from the catalog`() {
        val quota = AgentQuotaState(AgentQuota(listOf(QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 0.5)), asOf = now, source = AgentQuota.Source.CLAUDE_TURN))
        val r = usageLimitsReport(
            inputs(
                quotas = mapOf("claude-acp" to quota, "kiro" to AgentQuotaState()),
                spend = listOf(AgentSpend("codex-acp", "USD", 1.0, 3)),
            ),
        )
        assertEquals(listOf("claude-acp", "codex-acp"), r.agents.map { it.agentId }.sorted())
        assertEquals(QuotaSupport.AFTER_TURN, r.agents.single { it.agentId == "claude-acp" }.support)
        assertEquals(QuotaSupport.PROBE, r.agents.single { it.agentId == "codex-acp" }.support)
        assertTrue(r.agents.none { it.name.isBlank() })
    }

    @Test
    fun `the agent whose chat opened the page is listed with nothing known of it, once`() {
        val empty = inputs()
        assertTrue(usageLimitsReport(empty).agents.isEmpty())
        val row = usageLimitsReport(empty.copy(chatAgent = "opencode")).agents.single()
        assertEquals(AgentLimitsRow("opencode", "OpenCode", QuotaSupport.NONE), row)
        val known = inputs(spend = listOf(AgentSpend("opencode", "USD", 1.0, 3))).copy(chatAgent = "opencode")
        assertEquals(1, usageLimitsReport(known).agents.size)
    }

    private fun row(id: String, balance: ProviderBalance? = null, hit: LimitHit? = null) = ProviderLimitsRow(
        id, id, ApiFormat.OPENAI_CHAT,
        balance = balance?.let { BalanceView.Known(BalanceSource.OPENROUTER, BalanceState(it)) } ?: BalanceView.Unsupported,
        hit = hit,
    )

    private fun agent(used: Double, limited: Boolean = false, resetsAt: Long? = null) = dev.locus.core.data.usage.AgentLimitsRow(
        "claude-acp", "Claude", QuotaSupport.AFTER_TURN,
        AgentQuotaState(AgentQuota(listOf(QuotaWindow(QuotaWindow.Kind.FIVE_HOUR, used = used, limited = limited, resetsAt = resetsAt)), asOf = now, source = AgentQuota.Source.CLAUDE_TURN)),
    )

    @Test
    fun `the headline is the tightest limit`() {
        assertNull(limitHeadline(listOf(row("a")), emptyList(), now))
        val cap = row("or", ProviderBalance(left = listOf(Money(1.0, "USD")), cap = Money(10.0, "USD"), asOf = now))
        // 90% of the cap used beats a window at 40%.
        assertIs<LimitHeadline.Cap>(limitHeadline(listOf(cap), listOf(agent(0.4)), now))
        assertIs<LimitHeadline.Window>(limitHeadline(listOf(cap), listOf(agent(0.95)), now))
        // A plain balance only when nothing else is known.
        val bal = row("ds", ProviderBalance(left = listOf(Money(5.0, "CNY")), asOf = now))
        assertIs<LimitHeadline.Window>(limitHeadline(listOf(bal), listOf(agent(0.1)), now))
        assertIs<LimitHeadline.Balance>(limitHeadline(listOf(bal), emptyList(), now))
        // A limit reached and not yet reset comes first; once it has reset, it's gone.
        val hit = row("cg", hit = LimitHit(now - hour, now + hour))
        assertEquals(LimitHeadline.Reached("cg", now + hour), limitHeadline(listOf(cap, hit), listOf(agent(0.99)), now))
        assertIs<LimitHeadline.Window>(limitHeadline(listOf(row("cg", hit = LimitHit(now - 2 * hour, now - hour))), listOf(agent(0.2)), now))
        // A hit with no reset counts for a day.
        assertIs<LimitHeadline.Reached>(limitHeadline(listOf(row("x", hit = LimitHit(now - hour))), emptyList(), now))
        assertNull(limitHeadline(listOf(row("x", hit = LimitHit(now - 25 * hour))), emptyList(), now))
        // An exhausted balance beats any share.
        val out = row("ds", ProviderBalance(left = listOf(Money(0.0, "CNY")), exhausted = true, asOf = now))
        assertEquals(LimitHeadline.Balance("ds", Money(0.0, "CNY"), exhausted = true), limitHeadline(listOf(out), listOf(agent(0.99)), now))
        // A window whose reset passed isn't current.
        assertNull(limitHeadline(emptyList(), listOf(agent(0.99, resetsAt = now - 1)), now))
    }

    @Test
    fun `a provider's own limit is worth a word from 80 percent, when reached, or out of balance`() {
        fun cap(left: Double) = row("or", ProviderBalance(left = listOf(Money(left, "USD")), cap = Money(10.0, "USD"), asOf = now))
        assertNull(nearLimit(row("a"), now))
        assertNull(nearLimit(cap(2.5), now))
        assertIs<LimitHeadline.Cap>(nearLimit(cap(1.8), now))
        // A plain balance has no share to judge; an exhausted one does.
        assertNull(nearLimit(row("ds", ProviderBalance(left = listOf(Money(0.5, "USD")), asOf = now)), now))
        assertIs<LimitHeadline.Balance>(nearLimit(row("ds", ProviderBalance(left = listOf(Money(0.0, "USD")), exhausted = true, asOf = now)), now))
        // A limit reached, until it resets.
        assertEquals(LimitHeadline.Reached("cg", now + hour), nearLimit(row("cg", hit = LimitHit(now - hour, now + hour)), now))
        assertNull(nearLimit(row("cg", hit = LimitHit(now - 2 * hour, now - hour)), now))
    }

    @Test
    fun `the headline is worked out again when a limit resets or goes stale`() {
        assertNull(nextLimitChange(listOf(row("a")), emptyList(), now))
        // The earliest of a reached limit's reset, a key cap's reset and an agent window's reset.
        val hit = row("cg", hit = LimitHit(now - hour, now + 3 * hour))
        val cap = row("or", ProviderBalance(left = listOf(Money(1.0, "USD")), cap = Money(10.0, "USD"), capResetsAt = now + 2 * hour, asOf = now))
        assertEquals(now + hour, nextLimitChange(listOf(hit, cap), listOf(agent(0.5, resetsAt = now + hour)), now))
        assertEquals(now + 2 * hour, nextLimitChange(listOf(hit, cap), emptyList(), now))
        // A hit with no reset goes stale a day after it.
        assertEquals(now - hour + 24 * hour, nextLimitChange(listOf(row("x", hit = LimitHit(now - hour))), emptyList(), now))
        // Times already past don't count.
        assertNull(nextLimitChange(listOf(row("x", hit = LimitHit(now - 2 * hour, now - hour))), emptyList(), now))
    }
}
