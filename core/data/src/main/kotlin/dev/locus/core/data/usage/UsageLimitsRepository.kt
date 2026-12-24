package dev.locus.core.data.usage

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentQuotas
import dev.locus.core.data.acp.AgentTurns
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.repository.AnalyticsPeriod
import dev.locus.core.data.repository.AnalyticsReport
import dev.locus.core.data.repository.AnalyticsRepository
import dev.locus.core.data.repository.SettingsRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Usage & limits (docs/design/usage-limits.md): Locus's spend per provider, each provider's own balance and rate limits,
 * the limits it hit, and the coding agents' plans and reported cost, in one report. Nothing here polls: balances are
 * read when the screen opens (when older than 15 minutes) and on Refresh; agents' plans as the Agents screen reads them.
 */
@Singleton
class UsageLimitsRepository @Inject constructor(
    private val settings: SettingsRepository,
    private val analytics: AnalyticsRepository,
    private val limits: ProviderLimits,
    private val quotas: AgentQuotas,
    private val turns: AgentTurns,
    private val agents: ExternalAgents,
) {
    private fun inputs(month: Flow<AnalyticsReport?>, zone: ZoneId): Flow<UsageLimitsInputs> = combine(
        settings.settings,
        month,
        combine(limits.rateLimits, limits.hits, limits.balances, ::Triple),
        quotas.states,
        turns.spend(monthStart(zone)),
    ) { s, m, (rates, hits, balances), q, spend ->
        UsageLimitsInputs(s.providers, s.customAgents, m, rates, hits, balances, q, spend)
    }

    /**
     * The whole report, with the last 30 days' spend once Insights' report is built (null spend until then). [chatAgent]: the
     * coding agent whose chat opened the page, listed whatever is known of it.
     */
    fun report(chatAgent: String? = null, zone: ZoneId = ZoneId.systemDefault()): Flow<UsageLimitsReport> =
        inputs(analytics.report(AnalyticsPeriod.Month, zone).onStart<AnalyticsReport?> { emit(null) }, zone)
            .map { usageLimitsReport(it.copy(chatAgent = chatAgent)) }.distinctUntilChanged()

    /**
     * The tightest limit known, for the usage widget: no spend figures, so no report is built for it. Worked out again
     * when a limit resets or a reached limit goes stale ([nextLimitChange]), so "Limit reached" never outlives it.
     */
    fun headline(now: () -> Long = System::currentTimeMillis, zone: ZoneId = ZoneId.systemDefault()): Flow<LimitHeadline?> =
        inputs(flowOf(null), zone).map { usageLimitsReport(it) }.followingClock(now) { r, at -> limitHeadline(r.providers, r.agents, at) }

    /**
     * [providerId]'s own limit while it's reached or at least 80% used ([dev.locus.core.data.usage.nearLimit]), for the
     * model picker: only what Locus already read, so nothing is asked for it.
     */
    fun nearLimit(providerId: String, now: () -> Long = System::currentTimeMillis): Flow<LimitHeadline?> =
        combine(settings.settings, limits.hits, limits.balances) { s, hits, balances ->
            usageLimitsReport(UsageLimitsInputs(s.providers.filter { it.id == providerId }, emptyList(), null, emptyMap(), hits, balances, emptyMap(), emptyList()))
        }.followingClock(now) { r, at -> r.providers.firstOrNull()?.let { nearLimit(it, at) } }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun Flow<UsageLimitsReport>.followingClock(now: () -> Long, pick: (UsageLimitsReport, Long) -> LimitHeadline?): Flow<LimitHeadline?> =
        distinctUntilChanged().transformLatest { r ->
            while (true) {
                val at = now()
                emit(pick(r, at))
                val next = nextLimitChange(r.providers, r.agents, at) ?: break
                delay((next - at).coerceAtLeast(MIN_WAIT_MS))
            }
        }.distinctUntilChanged()

    /** The screen opened: balances older than 15 minutes are read, and agents' plans as often as each allows. */
    suspend fun opened() {
        limits.refreshBalances(settings.settings.first().providers)
        agents.refreshIfStale()
    }

    /** The user's Refresh: every balance, and every agent plan Locus reads, now. */
    suspend fun refresh() {
        val s = settings.settings.first()
        limits.refreshBalances(s.providers, force = true)
        quotas.states.value.keys.filter { AgentQuotas.support(it) == QuotaSupport.PROBE }
            .mapNotNull { AgentCatalog.find(it, s.customAgents) }
            .forEach { quotas.refresh(it, force = true) }
    }

    private fun monthStart(zone: ZoneId): Long = LocalDate.now(zone).minusDays(MONTH_DAYS - 1L).atStartOfDay(zone).toInstant().toEpochMilli()

    private companion object {
        const val MONTH_DAYS = 30
        const val MIN_WAIT_MS = 1_000L
    }
}
