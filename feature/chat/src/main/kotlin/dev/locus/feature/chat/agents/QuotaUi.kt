package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentQuota
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.AgentQuotas
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.QuotaProblem
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.color
import dev.locus.feature.chat.ContextMeter
import dev.locus.feature.chat.R

/**
 * The agent's plan: each window with a meter, what's left and when it resets; the plan's name; when it was read and
 * why a check failed; Refresh ([onRefresh], for agents Locus reads); "Check in terminal" for Antigravity.
 */
@Composable
internal fun PlanSection(
    agentName: String,
    view: QuotaView,
    now: Long,
    onRefresh: (() -> Unit)?,
    onTerminal: (String) -> Unit,
    chatCredits: Double? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        val known = view as? QuotaView.Known
        val canRefresh = known?.support == QuotaSupport.PROBE && !known.state.checking && onRefresh != null
        SectionLabel(stringResource(R.string.quota_title), action = stringResource(R.string.quota_refresh).takeIf { canRefresh }, onAction = onRefresh.takeIf { canRefresh })
        when (view) {
            is QuotaView.Known -> KnownPlan(agentName, view, now)
            QuotaView.Terminal -> {
                SupportingText(stringResource(R.string.quota_terminal_body, agentName), style = LocusType.rowSupporting)
                OutlinedButton(onClick = { onTerminal(AgentQuotas.ANTIGRAVITY_COMMAND) }) {
                    Icon(LocusIcons.Terminal, contentDescription = null, Modifier.padding(end = Spacing.sm))
                    Text(stringResource(R.string.quota_terminal_action))
                }
            }
            QuotaView.ProviderDependent -> SupportingText(stringResource(R.string.quota_provider_dependent, agentName), style = LocusType.rowSupporting)
            QuotaView.SignIn -> SupportingText(stringResource(R.string.quota_sign_in_first, agentName), style = LocusType.rowSupporting)
            is QuotaView.Ssh -> SupportingText(stringResource(R.string.quota_ssh, view.host), style = LocusType.rowSupporting)
        }
        if (chatCredits != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.quota_chat_credits), Modifier.weight(1f), style = LocusType.rowSupporting)
                Text(stringResource(R.string.quota_credits_value, amount(chatCredits)), style = LocusType.mono)
            }
        }
    }
}

@Composable
private fun KnownPlan(agentName: String, view: QuotaView.Known, now: Long) {
    val state = view.state
    val quota = state.quota
    when {
        quota != null -> Reading(agentName, state, quota, now)
        state.checking -> Checking()
        state.problem != null -> SupportingText(problemText(state.problem ?: QuotaProblem.FAILED, agentName), style = LocusType.rowSupporting)
        view.support == QuotaSupport.AFTER_TURN -> SupportingText(stringResource(R.string.quota_after_turn, agentName), style = LocusType.rowSupporting)
        else -> SupportingText(stringResource(R.string.quota_not_checked, agentName), style = LocusType.rowSupporting)
    }
    if (view.support == QuotaSupport.PROBE) SupportingText(stringResource(R.string.quota_read_note, agentName))
}

/** A reading: the plan's name, its windows, when and where it came from, and why the last check failed. */
@Composable
private fun Reading(agentName: String, state: AgentQuotaState, quota: AgentQuota, now: Long) {
    quota.plan?.let { Text(stringResource(R.string.quota_plan_name, it), style = LocusType.rowTitle) }
    quota.windows.forEach { WindowRow(it, now) }
    val stale = quotaStale(state, quota, now)
    val from = when (quota.source) {
        AgentQuota.Source.CLAUDE_TURN -> stringResource(R.string.quota_from_last_reply, agentName)
        AgentQuota.Source.CODEX_SESSION_FILE -> stringResource(R.string.quota_from_session_file, agentName)
        else -> null
    }
    val note = listOfNotNull(stale?.let { stringResource(R.string.quota_as_of, it).replaceFirstChar { c -> c.uppercase() } }, from).joinToString(" · ")
    if (note.isNotEmpty()) SupportingText(note)
    if (state.checking) Checking()
    state.problem?.let { SupportingText(problemText(it, agentName)) }
}

@Composable
private fun Checking() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        InlineSpinner(size = IconSize.small)
        SupportingText(stringResource(R.string.quota_checking), style = LocusType.rowSupporting)
    }
}

/** One window: its name and what's left, a meter, and its reset (or that it has reset since). */
@Composable
private fun WindowRow(w: QuotaWindow, now: Long) {
    val tone = quotaTone(w)
    val expired = w.expired(now)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(windowLabel(w), Modifier.weight(1f), style = LocusType.rowSupporting)
            Text(
                if (expired) stringResource(R.string.quota_has_reset) else windowAmount(w),
                style = LocusType.label,
                color = if (tone == Tone.Neutral || expired) MaterialTheme.colorScheme.onSurface else tone.color(),
            )
        }
        val used = w.usedShare
        if (used != null && !expired) {
            Meter(used.toFloat(), tone = if (tone == Tone.Neutral) Tone.Brand else tone, size = MeterSize.Small, contentDescription = stringResource(R.string.quota_meter_description, windowLabel(w)))
        }
        val details = listOfNotNull(
            w.usedAmount?.let { u -> w.limitAmount?.let { l -> stringResource(R.string.quota_amount, amount(u), amount(l)) } },
            w.balance?.takeIf { w.usedShare != null }?.let { stringResource(R.string.quota_balance, it) },
            w.resetsAt?.let { at -> if (expired) stringResource(R.string.quota_reset_at, resetTime(at, now)) else stringResource(R.string.quota_resets, resetTime(at, now)) },
        )
        if (details.isNotEmpty()) SupportingText(details.joinToString(" · ").replaceFirstChar { it.uppercase() }, style = LocusType.mono)
    }
}

@Composable
@ReadOnlyComposable
private fun problemText(problem: QuotaProblem, agentName: String): String = when (problem) {
    QuotaProblem.OFFLINE -> stringResource(R.string.quota_problem_offline, agentName)
    QuotaProblem.SIGNED_OUT -> stringResource(R.string.quota_problem_signed_out, agentName)
    QuotaProblem.UNREADABLE -> stringResource(R.string.quota_problem_unreadable, agentName)
    QuotaProblem.TIMED_OUT -> stringResource(R.string.quota_problem_timed_out, agentName)
    QuotaProblem.LINUX_MISSING -> stringResource(R.string.quota_problem_linux)
    QuotaProblem.FAILED -> stringResource(R.string.quota_problem_failed, agentName)
}

/**
 * The header's usage button: the context meter once the agent reports its context (usage_update); before that, when
 * the agent has a plan section ([hasPlan], docs/design/external-agents.md, "Plan quota"), a gauge that opens the same sheet.
 */
@Composable
internal fun UsageButton(state: ExternalChatState, hasPlan: Boolean, onClick: () -> Unit) {
    val usage = state.transcript.usage
    if (usage != null) {
        ContextMeter(usage.fraction, usage.used, onClick = onClick)
    } else if (hasPlan) {
        IconButton(onClick = onClick) { Icon(LocusIcons.Gauge, contentDescription = stringResource(R.string.quota_open)) }
    }
}
