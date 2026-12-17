package dev.locus.feature.analytics

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.font.FontFamily
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentSpend
import dev.locus.core.data.repository.AnalyticsPeriod
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SupportingText
import java.time.LocalDate
import java.time.ZoneId

/**
 * One line of Insights' "Coding agents" (docs/design/external-agents.md, "After a turn"): what an agent said its turns
 * cost in the period, in one currency, on its own plan. Never added to Locus's provider spend.
 */
data class AgentSpendLine(val agentId: String, val name: String, val cost: Double, val currency: String?, val turns: Int)

/** [spend] with each agent's name (the catalog's, a custom agent's, or its id when it's gone). */
internal fun agentSpendLines(spend: List<AgentSpend>, custom: List<dev.locus.core.model.CustomAgent>): List<AgentSpendLine> =
    spend.map { AgentSpendLine(it.agentId, AgentCatalog.find(it.agentId, custom)?.name ?: it.agentId, it.cost, it.currency, it.turns) }

/** When [period] starts, as the report counts it: today and the days before it, or everything for All. */
internal fun periodStart(period: AnalyticsPeriod, zone: ZoneId = ZoneId.systemDefault(), today: LocalDate = LocalDate.now(zone)): Long =
    period.days?.let { today.minusDays(it - 1L).atStartOfDay(zone).toInstant().toEpochMilli() } ?: 0L

/** "$1.24" in [currency] (USD when the agent named none), as the agent's usage sheet shows its cost. */
internal fun agentCost(amount: Double, currency: String?): String = runCatching {
    java.text.NumberFormat.getCurrencyInstance().apply { this.currency = java.util.Currency.getInstance(currency ?: "USD") }.format(amount)
}.getOrDefault(String.format(java.util.Locale.ROOT, "%.2f %s", amount, currency.orEmpty()).trim())

/**
 * Insights' "Coding agents": what coding agents said their turns cost, on their own plans, apart from Locus's spend
 * (docs/design/external-agents.md, "After a turn"). Nothing while the report loads or no agent reported a cost.
 */
internal fun androidx.compose.foundation.lazy.LazyListScope.agentSpendSection(state: AnalyticsUiState) {
    if (state.agents.isEmpty() || state.report == null) return
    item(key = "agents-label") { dev.locus.core.designsystem.SectionLabel(androidx.compose.ui.res.stringResource(R.string.analytics_section_agents)) }
    item(key = "agents-note") {
        dev.locus.core.designsystem.SectionNote(
            androidx.compose.ui.res.stringResource(R.string.analytics_agents_note),
            Modifier.padding(start = dev.locus.core.designsystem.Spacing.xs, bottom = dev.locus.core.designsystem.Spacing.sm),
        )
    }
    item(key = "agents") { AgentSpendCard(state.agents) }
}

/** Each agent's reported cost in the period, with how many turns reported one. */
@Composable
internal fun AgentSpendCard(lines: List<AgentSpendLine>, modifier: Modifier = Modifier) {
    CardGroup(modifier) {
        lines.forEachIndexed { i, line ->
            if (i > 0) GroupDivider()
            ListRow(
                title = line.name,
                trailing = {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(agentCost(line.cost, line.currency), style = LocusType.rowTitle.copy(fontFamily = FontFamily.Monospace))
                        SupportingText(pluralStringResource(R.plurals.analytics_agents_turns, line.turns, line.turns), style = LocusType.mono)
                    }
                },
            )
        }
    }
}
