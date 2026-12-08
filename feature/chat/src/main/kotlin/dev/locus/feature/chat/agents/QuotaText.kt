package dev.locus.feature.chat.agents

// The plan's words: what's left, its tone, labels, reset times and amounts (docs/design/external-agents.md, "Plan quota").

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentQuota
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.formatDateTime
import dev.locus.feature.chat.R
import java.text.NumberFormat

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
internal fun percentLeft(used: Double): Int = (PERCENT - kotlin.math.ceil(used * PERCENT - ROUNDING)).toInt().coerceIn(0, PERCENT)

/** Keeps 88% used from reading as 88.0000001% (12% left, not 11%). */
private const val ROUNDING = 1e-9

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
internal fun quotaStale(state: AgentQuotaState, quota: AgentQuota, now: Long): String? {
    val old = now - quota.asOf > FRESH_MS || state.problem != null || quota.source != AgentQuota.Source.CODEX_APP_SERVER &&
        quota.source != AgentQuota.Source.COPILOT && quota.source != AgentQuota.Source.KIRO
    return if (old) formatDateTime(quota.asOf, if (now - quota.asOf < DAY_MS) DateSkeleton.TIME else DateSkeleton.DAY_MONTH_TIME) else null
}

/** "5-hour", "Weekly · Opus", "Premium requests". */
@Composable
@ReadOnlyComposable
internal fun windowLabel(w: QuotaWindow): String {
    val base = kindLabel(w)
    // A credits window named by the vendor ("Welcome credits") is that name alone.
    val scope = w.scope
    return when {
        scope == null -> base
        w.kind == QuotaWindow.Kind.CREDITS || w.kind == QuotaWindow.Kind.OTHER -> scope.replaceFirstChar { it.uppercase() }
        else -> "$base · $scope"
    }
}

/** The window's kind as words: "5-hour", "Weekly", "3-day". */
@Composable
@ReadOnlyComposable
private fun kindLabel(w: QuotaWindow): String = when (w.kind) {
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
internal fun amount(value: Double): String {
    val locale = LocalResources.current.configuration.locales[0]
    return NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }.format(value)
}

