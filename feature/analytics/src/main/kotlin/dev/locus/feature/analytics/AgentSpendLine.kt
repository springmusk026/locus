package dev.locus.feature.analytics

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentSpend
import dev.locus.core.data.repository.AnalyticsPeriod
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.moneyAmount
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
    moneyAmount(java.util.Locale.getDefault(), amount, currency ?: "USD")
}.getOrDefault(String.format(java.util.Locale.ROOT, "%.2f %s", amount, currency.orEmpty()).trim())

/**
 * Insights' "Coding agents": what coding agents said their turns cost, on their own plans, apart from Locus's spend
 * (docs/design/external-agents.md, "After a turn"). Nothing while the report loads or no agent reported a cost.
 */
internal fun LazyListScope.agentSpendSection(state: AnalyticsUiState) {
    if (state.agents.isEmpty() || state.report == null) return
    item(key = "agents-label") { SectionLabel(stringResource(R.string.analytics_section_agents), large = true) }
    item(key = "agents-note") { SectionNote(stringResource(R.string.analytics_agents_note), Modifier.padding(bottom = Spacing.md)) }
    item(key = "agents") { AgentSpendList(state.agents) }
}

/** Each agent's reported cost in the period, with how many turns reported one. */
@Composable
private fun AgentSpendList(lines: List<AgentSpendLine>) = JoinedList {
    lines.forEach { line ->
        piece {
            ListRow(
                title = line.name,
                subtitle = pluralStringResource(R.plurals.analytics_agents_turns, line.turns, line.turns),
                trailing = { Text(agentCost(line.cost, line.currency), style = RowFigure) },
                strong = true,
            )
        }
    }
}
