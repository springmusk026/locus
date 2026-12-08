package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentQuota
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.AgentQuotas
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.QuotaProblem
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.designsystem.DateSkeleton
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
import dev.locus.core.designsystem.formatDateTime
import dev.locus.feature.chat.R
import java.text.NumberFormat

/** What an agent's plan section shows (docs/design/external-agents.md, "Plan quota"). */
internal sealed interface QuotaView {
    /** Read from the vendor's tool, or told after turns: whatever is known ([state]) and how ([support]). */
    data class Known(val support: QuotaSupport, val state: AgentQuotaState) : QuotaView

    /** Antigravity: only the user asks, in the terminal. */
    data object Terminal : QuotaView

    /** OpenCode: its plan is its provider's. */
    data object ProviderDependent : QuotaView

    /** The agent isn't signed in on the phone. */
    data object SignIn : QuotaView

    /** The chat runs on [host] over SSH: its sign-in may be another account's, so the plan isn't read. */
    data class Ssh(val host: String) : QuotaView
}

/** The plan section for an agent on the Agents screen; null when there's nothing to say (not on the phone, custom agents). */
internal fun quotaView(row: AgentRow, state: AgentQuotaState?): QuotaView? {
    val support = AgentQuotas.support(row.spec.id)
    return when {
        row.spec.custom || !phoneReady(row) -> null
        row.spec.id == OPENCODE -> QuotaView.ProviderDependent
        support == QuotaSupport.NONE -> null
        row.status == AgentPhoneStatus.NEEDS_SIGN_IN -> QuotaView.SignIn
        support == QuotaSupport.TERMINAL -> QuotaView.Terminal
        else -> QuotaView.Known(support, state ?: AgentQuotaState())
    }
}

/** The plan section in a chat: on the phone as on the Agents screen; over SSH, not read. */
internal fun quotaView(spec: ExternalAgentSpec, sshHost: String?, state: AgentQuotaState?): QuotaView? {
    val support = AgentQuotas.support(spec.id)
    return when {
        spec.custom -> null
        spec.id == OPENCODE -> QuotaView.ProviderDependent
        support == QuotaSupport.NONE -> null
        sshHost != null -> QuotaView.Ssh(sshHost)
        support == QuotaSupport.TERMINAL -> QuotaView.Terminal
        else -> QuotaView.Known(support, state ?: AgentQuotaState())
    }
}

private const val OPENCODE = "opencode"
private const val PERCENT = 100
private const val CAUTION_FROM = 0.8
private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24 * HOUR_MS
private const val WEEK_MS = 7 * DAY_MS
private const val MINUTES_PER_HOUR = 60
private const val MINUTES_PER_DAY = 1_440

/** A reading older than this, or one a failed check left, shows its time ("as of 10:40"). */
private const val FRESH_MS = 5 * 60_000L

/** How a window's use reads: caution from 80% used (or the vendor's warning), critical at the limit. */
internal fun quotaTone(window: QuotaWindow): Tone {
    val used = window.usedShare
    return when {
        window.limited || (used != null && used >= 1.0) -> Tone.Critical
        window.warning || (used != null && used >= CAUTION_FROM) -> Tone.Caution
        else -> Tone.Neutral
    }
}

/** Whole percent left of a share used, rounded down: 100% only when nothing is used. */
internal fun percentLeft(used: Double): Int = (PERCENT - kotlin.math.ceil(used * PERCENT - 1e-9)).toInt().coerceIn(0, PERCENT)

/** The row's line: the tightest window ("Weekly 12% left · resets Mon"), checking, or unavailable; with its tone. Null: nothing. */
@Composable
internal fun quotaLine(view: QuotaView?, now: Long): Pair<String, Tone>? {
    val known = view as? QuotaView.Known ?: return null
    val state = known.state
    val quota = state.quota
    val window = quota?.tightest(now)
    return when {
        window != null -> {
            val parts = listOfNotNull(windowLabel(window) + " " + windowAmount(window), window.resetsAt?.let { stringResource(R.string.quota_resets, resetTime(it, now)) })
            val stale = quotaStale(state, quota, now)
            (parts + listOfNotNull(stale?.let { stringResource(R.string.quota_as_of, it) })).joinToString(" · ") to quotaTone(window)
        }
        state.checking -> stringResource(R.string.quota_checking) to Tone.Neutral
        state.problem != null && known.support == QuotaSupport.PROBE -> stringResource(R.string.quota_unavailable) to Tone.Neutral
        else -> null
    }
}

/** "as of 10:40" when the reading is old, came from an earlier turn or file, or the last check failed; null when it's fresh. */
@Composable
@ReadOnlyComposable
private fun quotaStale(state: AgentQuotaState, quota: AgentQuota, now: Long): String? {
    val old = now - quota.asOf > FRESH_MS || state.problem != null || quota.source != AgentQuota.Source.CODEX_APP_SERVER &&
        quota.source != AgentQuota.Source.COPILOT && quota.source != AgentQuota.Source.KIRO
    return if (old) formatDateTime(quota.asOf, if (now - quota.asOf < DAY_MS) DateSkeleton.TIME else DateSkeleton.DAY_MONTH_TIME) else null
}

/** "5-hour", "Weekly · Opus", "Premium requests". */
@Composable
@ReadOnlyComposable
internal fun windowLabel(w: QuotaWindow): String {
    val base = when (w.kind) {
        QuotaWindow.Kind.FIVE_HOUR -> stringResource(R.string.quota_window_five_hour)
        QuotaWindow.Kind.WEEKLY -> stringResource(R.string.quota_window_weekly)
        QuotaWindow.Kind.MONTHLY -> stringResource(R.string.quota_window_monthly)
        QuotaWindow.Kind.CREDITS -> stringResource(R.string.quota_window_credits)
        QuotaWindow.Kind.PREMIUM_REQUESTS -> stringResource(R.string.quota_window_premium)
        QuotaWindow.Kind.WINDOW -> w.minutes?.let { m ->
            if (m % MINUTES_PER_DAY == 0) stringResource(R.string.quota_window_days, m / MINUTES_PER_DAY) else stringResource(R.string.quota_window_hours, (m + MINUTES_PER_HOUR - 1) / MINUTES_PER_HOUR)
        } ?: stringResource(R.string.quota_window_other)
        QuotaWindow.Kind.OTHER -> stringResource(R.string.quota_window_other)
    }
    // A credits window named by the vendor ("Welcome credits") is that name alone.
    val scope = w.scope
    return when {
        scope == null -> base
        w.kind == QuotaWindow.Kind.CREDITS || w.kind == QuotaWindow.Kind.OTHER -> scope.replaceFirstChar { it.uppercase() }
        else -> "$base · $scope"
    }
}

/** "12% left", "Unlimited", "Balance 12.50", "Limit reached", "Near the limit". */
@Composable
@ReadOnlyComposable
internal fun windowAmount(w: QuotaWindow): String {
    val used = w.usedShare
    return when {
        w.unlimited -> stringResource(R.string.quota_unlimited)
        used != null -> stringResource(R.string.quota_left, percentLeft(used))
        w.balance != null -> stringResource(R.string.quota_balance, w.balance.orEmpty()).replaceFirstChar { it.uppercase() }
        w.warning -> stringResource(R.string.quota_near_limit)
        else -> stringResource(R.string.quota_within_limit)
    }
}

/** A reset as the phone writes it: the time today, the weekday this week, else the date. */
@Composable
@ReadOnlyComposable
internal fun resetTime(at: Long, now: Long): String = when {
    at - now < DAY_MS -> formatDateTime(at, DateSkeleton.TIME)
    at - now < WEEK_MS -> formatDateTime(at, WEEKDAY_TIME)
    else -> formatDateTime(at, DateSkeleton.DAY_MONTH)
}

private const val WEEKDAY_TIME = "EEEjmm"

@Composable
@ReadOnlyComposable
private fun amount(value: Double): String {
    val locale = LocalResources.current.configuration.locales[0]
    return NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }.format(value)
}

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
        quota != null -> {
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
        state.checking -> Checking()
        state.problem != null -> SupportingText(problemText(state.problem ?: QuotaProblem.FAILED, agentName), style = LocusType.rowSupporting)
        view.support == QuotaSupport.AFTER_TURN -> SupportingText(stringResource(R.string.quota_after_turn, agentName), style = LocusType.rowSupporting)
        else -> SupportingText(stringResource(R.string.quota_not_checked, agentName), style = LocusType.rowSupporting)
    }
    if (view.support == QuotaSupport.PROBE) SupportingText(stringResource(R.string.quota_read_note, agentName))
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
