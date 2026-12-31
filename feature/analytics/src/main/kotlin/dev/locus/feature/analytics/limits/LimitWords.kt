package dev.locus.feature.analytics.limits

import android.content.Context
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.data.usage.Money
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.formatDateTime
import dev.locus.core.designsystem.moneyAmount
import dev.locus.feature.analytics.R

/**
 * Usage & limits' words for plan windows, times and the tightest limit, in the app's language
 * (docs/design/usage-limits.md). Shared by the screen and the usage widget, so both say the same thing.
 */
object LimitWords {
    private const val PERCENT = 100
    private const val CAUTION_FROM = 0.8
    private const val ROUNDING = 1e-9
    private const val DAY_MS = 86_400_000L
    private const val WEEK_MS = 7 * DAY_MS
    private const val MINUTES_PER_HOUR = 60
    private const val MINUTES_PER_DAY = 1_440
    private const val WEEKDAY_TIME = "EEEjmm"

    /** Whole percent left of a share used, rounded down: 100% only when nothing is used. */
    fun percentLeft(used: Double): Int = (PERCENT - kotlin.math.ceil(used * PERCENT - ROUNDING)).toInt().coerceIn(0, PERCENT)

    /** Caution from 80% used (or the vendor's warning), critical at the limit. */
    fun tone(window: QuotaWindow): Tone {
        val used = window.usedShare
        return when {
            window.limited || (used != null && used >= 1.0) -> Tone.Critical
            window.warning || (used != null && used >= CAUTION_FROM) -> Tone.Caution
            else -> Tone.Neutral
        }
    }

    /** "5-hour", "Weekly · Opus", "Premium requests", "Welcome credits". */
    fun windowLabel(context: Context, w: QuotaWindow): String {
        val res = context.resources
        val base = when (w.kind) {
            QuotaWindow.Kind.FIVE_HOUR -> res.getString(R.string.limits_window_five_hour)
            QuotaWindow.Kind.WEEKLY -> res.getString(R.string.limits_window_weekly)
            QuotaWindow.Kind.MONTHLY -> res.getString(R.string.limits_window_monthly)
            QuotaWindow.Kind.CREDITS -> res.getString(R.string.limits_window_credits)
            QuotaWindow.Kind.PREMIUM_REQUESTS -> res.getString(R.string.limits_window_premium)
            QuotaWindow.Kind.WINDOW -> w.minutes?.let { m ->
                if (m % MINUTES_PER_DAY == 0) res.getString(R.string.limits_window_days, m / MINUTES_PER_DAY)
                else res.getString(R.string.limits_window_hours, (m + MINUTES_PER_HOUR - 1) / MINUTES_PER_HOUR)
            } ?: res.getString(R.string.limits_window_other)
            QuotaWindow.Kind.OTHER -> res.getString(R.string.limits_window_other)
        }
        val scope = w.scope ?: return base
        return if (w.kind == QuotaWindow.Kind.CREDITS || w.kind == QuotaWindow.Kind.OTHER) scope.replaceFirstChar { it.uppercase() } else "$base · $scope"
    }

    /** "12% left", "Unlimited", "Balance 12.50", "Near the limit", "Within the limit"; "Has reset" once its reset passed. */
    fun windowAmount(context: Context, w: QuotaWindow, now: Long): String {
        val res = context.resources
        val used = w.usedShare
        return when {
            w.expired(now) -> res.getString(R.string.limits_has_reset)
            w.unlimited -> res.getString(R.string.limits_unlimited)
            used != null -> res.getString(R.string.limits_left_percent, percentLeft(used))
            w.balance != null -> res.getString(R.string.limits_window_balance, w.balance.orEmpty())
            w.warning -> res.getString(R.string.limits_near_limit)
            else -> res.getString(R.string.limits_within_limit)
        }
    }

    /** A reset as the phone writes it: the time today, the weekday and time this week, else the date. */
    fun resetTime(context: Context, at: Long, now: Long): String = when {
        at - now < DAY_MS -> formatDateTime(context, at, DateSkeleton.TIME)
        at - now < WEEK_MS -> formatDateTime(context, at, WEEKDAY_TIME)
        else -> formatDateTime(context, at, DateSkeleton.DAY_MONTH)
    }

    /** "As of 9:40" (or with the date when it's not today). */
    fun asOf(context: Context, at: Long, now: Long): String =
        context.getString(R.string.limits_as_of, formatDateTime(context, at, if (now - at < DAY_MS) DateSkeleton.TIME else DateSkeleton.DAY_MONTH_TIME))

    /** "$12.40", "¥110.00", in the app's language. */
    fun money(context: Context, m: Money): String = runCatching {
        moneyAmount(context.resources.configuration.locales[0], m.amount, m.currency)
    }.getOrDefault("${m.amount} ${m.currency}")

    /**
     * The tightest limit in one line: "Claude · Weekly 12% left · resets Sat 9:05", "OpenRouter · $4.20 left of $10",
     * "DeepSeek · Balance ¥110.00", "ChatGPT · Limit reached · resets 14:00".
     */
    fun headline(context: Context, h: LimitHeadline, now: Long): String = h.name + " · " + headlineState(context, h, now)

    /** [headline] without whose limit it is: "Weekly 12% left · resets Sat 9:05". */
    fun headlineState(context: Context, h: LimitHeadline, now: Long): String {
        val res = context.resources
        val resets = when (h) {
            is LimitHeadline.Window -> h.window.resetsAt?.takeIf { it > now }
            is LimitHeadline.Cap -> h.resetsAt?.takeIf { it > now }
            is LimitHeadline.Reached -> h.resetsAt?.takeIf { it > now }
            is LimitHeadline.Balance -> null
        }?.let { res.getString(R.string.limits_resets, resetTime(context, it, now)) }
        val what = when (h) {
            is LimitHeadline.Window -> windowLabel(context, h.window) + " " + windowAmount(context, h.window, now)
            is LimitHeadline.Cap -> res.getString(R.string.limits_cap_left, money(context, h.left), money(context, h.cap))
            is LimitHeadline.Balance -> if (h.exhausted) res.getString(R.string.limits_exhausted_short) else res.getString(R.string.limits_balance, money(context, h.left))
            is LimitHeadline.Reached -> res.getString(R.string.limits_reached_short)
        }
        return listOfNotNull(what, resets).joinToString(" · ")
    }

    /** [h] with a provider's saved name as [providerName] shows it; an agent's name is its own. */
    fun named(h: LimitHeadline, providerName: (String) -> String): LimitHeadline = when (h) {
        is LimitHeadline.Window -> h
        is LimitHeadline.Cap -> h.copy(name = providerName(h.name))
        is LimitHeadline.Balance -> h.copy(name = providerName(h.name))
        is LimitHeadline.Reached -> h.copy(name = providerName(h.name))
    }

    /** How [h] reads: critical at a limit or out of balance, caution near one. */
    fun headlineTone(h: LimitHeadline): Tone = when (h) {
        is LimitHeadline.Window -> tone(h.window)
        is LimitHeadline.Cap -> when {
            h.left.amount <= 0 -> Tone.Critical
            h.cap.amount > 0 && 1 - h.left.amount / h.cap.amount >= CAUTION_FROM -> Tone.Caution
            else -> Tone.Neutral
        }
        is LimitHeadline.Balance -> if (h.exhausted) Tone.Critical else Tone.Neutral
        is LimitHeadline.Reached -> Tone.Critical
    }
}
