package dev.locus.core.data.usage

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.AgentQuotas
import dev.locus.core.data.acp.AgentSpend
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.data.repository.AnalyticsReport
import dev.locus.core.data.repository.CostEstimate
import dev.locus.core.llm.RateLimitReading
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.ProviderConfig

/** Where a provider's balance stands on Usage & limits. */
sealed interface BalanceView {
    /** The provider has no balance endpoint an ordinary key may call (or Locus doesn't know one). */
    data object Unsupported : BalanceView

    /** It has one: [state] is what Locus knows ([BalanceState.reading] null and not checking: not asked yet). */
    data class Known(val source: BalanceSource, val state: BalanceState) : BalanceView
}

/**
 * One provider on Usage & limits: what Locus spent on it in the last 30 days ([spend], an estimate from models.dev
 * prices, and its [tokens] and [requests]), its own [balance], the rate limits its last response stated, and the
 * last usage or spending limit it hit. [plan] for the ChatGPT plan, which publishes no usage figures.
 */
data class ProviderLimitsRow(
    val providerId: String,
    val name: String,
    val format: ApiFormat,
    /** Where it sends requests: for its logo. */
    val baseUrl: String = "",
    val spend: CostEstimate = CostEstimate(),
    val tokens: Long = 0,
    val requests: Int = 0,
    val balance: BalanceView = BalanceView.Unsupported,
    val rateLimits: RateLimitReading? = null,
    val hit: LimitHit? = null,
) {
    val plan: Boolean get() = format == ApiFormat.CHATGPT
}

/**
 * One coding agent on Usage & limits: its plan as Locus learned it ([quota], how in [support]), and what it said its
 * turns cost in the last 30 days ([spend], one per currency).
 */
data class AgentLimitsRow(
    val agentId: String,
    val name: String,
    val support: QuotaSupport,
    val quota: AgentQuotaState? = null,
    val spend: List<AgentSpend> = emptyList(),
)

/** Everything on Usage & limits. [pricesOn]: whether models.dev prices are on, so spend can be estimated at all. */
data class UsageLimitsReport(
    val providers: List<ProviderLimitsRow>,
    val agents: List<AgentLimitsRow>,
    val pricesOn: Boolean,
)

/** The inputs of [usageLimitsReport], as the repository collects them. */
data class UsageLimitsInputs(
    val providers: List<ProviderConfig>,
    val customAgents: List<CustomAgent>,
    /** Insights' 30-day report, for the spend per provider; null until it's built. */
    val month: AnalyticsReport?,
    val rateLimits: Map<String, RateLimitReading>,
    val hits: Map<String, LimitHit>,
    val balances: Map<String, BalanceState>,
    val quotas: Map<String, AgentQuotaState>,
    val agentSpend: List<AgentSpend>,
    /** The coding agent whose chat opened the page: listed even when Locus knows nothing of its plan, so the page can say so. */
    val chatAgent: String? = null,
)

/**
 * Usage & limits from its inputs. Pure. Providers: every cloud provider that needs a key or a sign-in, and any other
 * (a server on the user's network) that answered in the last 30 days; on-device models aren't listed (nothing to
 * limit). Most spent first, then by name. Agents: those Locus has a plan reading or a reported cost for, and the chat's.
 */
fun usageLimitsReport(input: UsageLimitsInputs): UsageLimitsReport {
    val month = input.month
    val costs = month?.cost?.models.orEmpty().groupBy { it.providerId }.mapValues { (_, l) -> l.fold(CostEstimate()) { a, m -> a.merge(m.cost) } }
    val usage = month?.models.orEmpty().groupBy { it.providerId }
    val providers = input.providers.filter { it.format != ApiFormat.ON_DEVICE }.mapNotNull { p ->
        val used = usage[p.id].orEmpty()
        val requests = used.sumOf { it.requests }
        if (!p.needsCredential && requests == 0) return@mapNotNull null
        val source = BalanceSource.of(p)
        ProviderLimitsRow(
            providerId = p.id,
            name = p.name,
            format = p.format,
            baseUrl = p.baseUrl,
            spend = costs[p.id] ?: CostEstimate(),
            tokens = used.sumOf { it.tokens },
            requests = requests,
            balance = source?.let { BalanceView.Known(it, input.balances[p.id] ?: BalanceState()) } ?: BalanceView.Unsupported,
            rateLimits = input.rateLimits[p.id],
            hit = input.hits[p.id],
        )
    }.sortedWith(compareByDescending<ProviderLimitsRow> { it.spend.usd }.thenByDescending { it.requests }.thenBy { it.name.lowercase() })
    val spendByAgent = input.agentSpend.groupBy { it.agentId }
    val agentIds = (input.quotas.filterValues { it.quota != null || it.checking || it.problem != null }.keys + spendByAgent.keys + setOfNotNull(input.chatAgent))
    val agents = agentIds.map { id ->
        AgentLimitsRow(
            agentId = id,
            name = AgentCatalog.find(id, input.customAgents)?.name ?: id,
            support = AgentQuotas.support(id),
            quota = input.quotas[id],
            spend = spendByAgent[id].orEmpty(),
        )
    }.sortedBy { it.name.lowercase() }
    return UsageLimitsReport(providers, agents, pricesOn = month?.cost?.pricesOn ?: false)
}

private fun CostEstimate.merge(o: CostEstimate) = CostEstimate(usd + o.usd, priced + o.priced, unpriced + o.unpriced, rough + o.rough, charged + o.charged, atLeast + o.atLeast)

/**
 * The one limit worth seeing at a glance (the usage widget and the top of Usage & limits): whatever is closest to
 * stopping work. Names are Locus's (a provider's or an agent's), amounts and times only.
 */
sealed interface LimitHeadline {
    val name: String

    /** A coding agent's plan window. */
    data class Window(override val name: String, val window: QuotaWindow) : LimitHeadline

    /** A provider key's spending cap: [left] of [cap], starting again at [resetsAt]. */
    data class Cap(override val name: String, val left: Money, val cap: Money, val resetsAt: Long?) : LimitHeadline

    /** A provider's account balance (the first currency); [exhausted] when the provider says it's not enough. */
    data class Balance(override val name: String, val left: Money, val exhausted: Boolean) : LimitHeadline

    /** The provider refused requests for a usage or spending limit; [resetsAt] when it said. */
    data class Reached(override val name: String, val resetsAt: Long?) : LimitHeadline
}

/** How long a limit hit with no reset time counts as current. */
private const val HIT_FRESH_MS = 24 * 3_600_000L
private const val EXHAUSTED_SCORE = 1.5
private const val REACHED_SCORE = 2.0
private const val WARNING_SCORE = 0.8

/**
 * The tightest limit across [providers] and [agents] at [now]: a limit reached (and not yet reset) first, then an
 * exhausted balance, then the highest share used of an agent window or a key cap; else the first balance known.
 * Null when Locus knows no limit at all. Pure.
 */
fun limitHeadline(providers: List<ProviderLimitsRow>, agents: List<AgentLimitsRow>, now: Long): LimitHeadline? {
    val scored = providers.flatMap { providerScores(it, now) } + agents.mapNotNull { a ->
        a.quota?.quota?.tightest(now)?.let { w -> (if (w.limited) REACHED_SCORE else w.usedShare ?: if (w.warning) WARNING_SCORE else 0.0) to LimitHeadline.Window(a.name, w) }
    }
    return scored.maxByOrNull { it.first }?.second
}

/**
 * [provider]'s own limit when it's worth a word before it stops work: reached and not yet reset, out of balance, or a
 * key cap at least 80% used at [now]. Null below that, and when Locus has no reading. Pure.
 */
fun nearLimit(provider: ProviderLimitsRow, now: Long): LimitHeadline? =
    providerScores(provider, now).filter { it.first >= WARNING_SCORE }.maxByOrNull { it.first }?.second

private fun ProviderLimitsRow.currentHit(now: Long): LimitHit? = hit?.takeIf { h -> h.resetsAt?.let { it > now } ?: (now - h.at < HIT_FRESH_MS) }

private fun providerScores(p: ProviderLimitsRow, now: Long): List<Pair<Double, LimitHeadline>> {
    val reached = p.currentHit(now)?.let { REACHED_SCORE to LimitHeadline.Reached(p.name, it.resetsAt) }
    val reading = (p.balance as? BalanceView.Known)?.state?.reading
    val cap = reading?.cap
    val left = reading?.left?.firstOrNull()
    val balance = when {
        reading == null || left == null -> null
        cap != null && cap.amount > 0 ->
            (if (reading.exhausted) EXHAUSTED_SCORE else 1 - left.amount / cap.amount) to LimitHeadline.Cap(p.name, left, cap, reading.capResetsAt)
        else -> (if (reading.exhausted) EXHAUSTED_SCORE else 0.0) to LimitHeadline.Balance(p.name, left, reading.exhausted)
    }
    return listOfNotNull(reached, balance)
}

/**
 * The next time after [now] at which [limitHeadline] could change with no new data: a limit reached resets or goes
 * stale, a key cap or an agent's window starts again. Null when nothing is due. Pure.
 */
fun nextLimitChange(providers: List<ProviderLimitsRow>, agents: List<AgentLimitsRow>, now: Long): Long? {
    val times = providers.flatMap { p ->
        val hit = p.currentHit(now)
        listOf(hit?.resetsAt ?: hit?.let { it.at + HIT_FRESH_MS }, (p.balance as? BalanceView.Known)?.state?.reading?.capResetsAt)
    } + agents.flatMap { a -> a.quota?.quota?.windows.orEmpty().map { it.resetsAt } }
    return times.filterNotNull().filter { it > now }.minOrNull()
}
