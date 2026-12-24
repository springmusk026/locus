package dev.locus.feature.analytics.limits

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import dev.locus.core.data.acp.AgentQuota
import dev.locus.core.data.acp.AgentQuotas
import dev.locus.core.data.acp.QuotaProblem
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.data.usage.AgentLimitsRow
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.analytics.R
import dev.locus.feature.analytics.agentCost

/**
 * One coding agent on Usage & limits: what it said its turns cost in the last 30 days, then its plan's windows as
 * Locus last read them (docs/design/external-agents.md, "Plan quota"), with when, and why a check failed. [host]: the
 * computer the chat runs on, null on this phone: Locus reads plans on the phone only, and says so.
 */
@Composable
internal fun AgentLimitsCard(row: AgentLimitsRow, now: Long, modifier: Modifier = Modifier, host: String? = null) {
    CardGroup(modifier) {
        val turns = row.spend.sumOf { it.turns }
        val costs = row.spend.filter { it.turns > 0 }.map { agentCost(it.cost, it.currency) }
        val count = if (turns > 0) pluralStringResource(R.plurals.analytics_agents_turns, turns, turns) else stringResource(R.string.limits_agent_no_cost)
        val stacked = largeFont()
        ListRow(
            title = row.name,
            subtitle = if (stacked && costs.isNotEmpty()) (costs + count).joinToString(" · ") else count,
            trailing = if (stacked || costs.isEmpty()) null else ({
                Column(horizontalAlignment = Alignment.End) {
                    costs.forEach { Text(it, style = LocusType.rowTitle.copy(fontFamily = FontFamily.Monospace), maxLines = 1, softWrap = false) }
                }
            }),
            subtitleMaxLines = Int.MAX_VALUE,
            titleMaxLines = 2,
        )
        Column(Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            if (host != null && row.support != QuotaSupport.NONE) HostPlan(row, now, host) else Plan(row, now)
        }
    }
}

/** The plan of an agent on [host], which may be signed in to another account: not read there, and a reading from this phone says it's that. */
@Composable
private fun HostPlan(row: AgentLimitsRow, now: Long, host: String) {
    if (row.quota?.quota == null) {
        SupportingText(stringResource(R.string.limits_agent_host, host, row.name))
    } else {
        SupportingText(stringResource(R.string.limits_agent_host_phone, host, row.name))
        Plan(row, now)
    }
}

@Composable
private fun Plan(row: AgentLimitsRow, now: Long) {
    val context = LocalContext.current
    val state = row.quota
    val quota = state?.quota
    quota?.plan?.let { SupportingText(stringResource(R.string.limits_agent_plan, it), style = LocusType.label) }
    quota?.windows?.forEach { Window(it, now) }
    when {
        state?.checking == true -> Checking(stringResource(R.string.limits_agent_checking))
        quota == null && state?.problem == null -> SupportingText(stringResource(noPlan(row), row.name))
    }
    val note = listOfNotNull(
        quota?.let { LimitWords.asOf(context, it.asOf, now) },
        quota?.source?.takeIf { it == AgentQuota.Source.CLAUDE_TURN || it == AgentQuota.Source.CODEX_SESSION_FILE }?.let { stringResource(R.string.limits_agent_from_reply, row.name) },
        state?.problem?.let { problem(it, row.name) },
    ).joinToString(" · ")
    if (note.isNotEmpty()) SupportingText(note)
}

/** Why there's no plan to show yet, by how Locus reads [row]'s plan. */
private fun noPlan(row: AgentLimitsRow): Int = when (row.support) {
    QuotaSupport.AFTER_TURN -> R.string.limits_agent_after_turn
    QuotaSupport.TERMINAL -> R.string.limits_agent_terminal
    QuotaSupport.NONE -> if (row.agentId == AgentQuotas.OPENCODE) R.string.limits_agent_none else R.string.limits_agent_unknown
    else -> R.string.limits_agent_not_checked
}

/** One window: its name and what's left, a meter, and its reset. */
@Composable
private fun Window(w: QuotaWindow, now: Long) {
    val context = LocalContext.current
    val tone = LimitWords.tone(w)
    val expired = w.expired(now)
    val value = listOfNotNull(
        LimitWords.windowAmount(context, w, now),
        w.resetsAt?.takeIf { !expired }?.let { stringResource(R.string.limits_resets, LimitWords.resetTime(context, it, now)) },
    ).joinToString(" · ")
    val label = LimitWords.windowLabel(context, w)
    KeyValueRow(label, value, tone = tone.takeIf { it != Tone.Neutral && !expired }, dense = true)
    val used = w.usedShare
    if (used != null && !expired) {
        Meter(used.toFloat(), tone = if (tone == Tone.Neutral) Tone.Brand else tone, size = MeterSize.Small, contentDescription = stringResource(R.string.limits_meter_description, label))
    }
}

@Composable
private fun problem(p: QuotaProblem, name: String): String = when (p) {
    QuotaProblem.OFFLINE -> stringResource(R.string.limits_problem_offline, name)
    QuotaProblem.SIGNED_OUT -> stringResource(R.string.limits_agent_signed_out, name)
    QuotaProblem.LINUX_MISSING -> stringResource(R.string.limits_agent_linux)
    QuotaProblem.UNREADABLE -> stringResource(R.string.limits_problem_unreadable, name)
    QuotaProblem.TIMED_OUT, QuotaProblem.FAILED -> stringResource(R.string.limits_agent_problem, name)
}
