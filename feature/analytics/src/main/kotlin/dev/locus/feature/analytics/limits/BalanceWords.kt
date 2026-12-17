package dev.locus.feature.analytics.limits

import android.content.Context
import dev.locus.core.data.usage.BalanceProblem
import dev.locus.core.data.usage.CapPeriod
import dev.locus.core.data.usage.ProviderBalance
import dev.locus.core.designsystem.compactCount
import dev.locus.core.llm.LimitCounter
import dev.locus.core.llm.RateLimitReading
import dev.locus.feature.analytics.R

/** One line of a provider's balance: its [label] ("Balance", "Weekly key limit") and [value], with a meter when it's a cap. */
data class BalanceLine(val label: String, val value: String, val fraction: Float? = null, val critical: Boolean = false)

/** Usage & limits' words for a provider's own balance and rate limits (docs/design/usage-limits.md). */
internal object BalanceWords {
    /** The lines a balance reading shows: the cap or the balance, the month's spend, free requests, and whether it's run out. */
    fun lines(context: Context, b: ProviderBalance, now: Long): List<BalanceLine> {
        val res = context.resources
        val out = mutableListOf<BalanceLine>()
        val cap = b.cap
        val left = b.left.firstOrNull()
        if (cap != null && left != null) {
            val label = res.getString(capLabel(b))
            val value = listOfNotNull(
                res.getString(R.string.limits_cap_left, LimitWords.money(context, left), LimitWords.money(context, cap)),
                b.capResetsAt?.takeIf { it > now }?.let { res.getString(R.string.limits_resets, LimitWords.resetTime(context, it, now)) },
            ).joinToString(" · ")
            val used = if (cap.amount > 0) (1 - left.amount / cap.amount).toFloat().coerceIn(0f, 1f) else null
            out += BalanceLine(label, value, used, critical = b.exhausted)
        } else {
            b.left.forEach { m -> out += BalanceLine(res.getString(R.string.limits_balance_label), LimitWords.money(context, m), critical = b.exhausted) }
        }
        b.spentThisMonth?.let { out += BalanceLine(res.getString(R.string.limits_spent_month), LimitWords.money(context, it)) }
        val freeLimit = b.freeRequestsLimit
        if (freeLimit != null) {
            out += BalanceLine(res.getString(R.string.limits_free_requests), res.getString(R.string.limits_of, "${b.freeRequestsUsed ?: 0}", "$freeLimit"))
        }
        if (b.exhausted) out += BalanceLine(res.getString(R.string.limits_exhausted_label), res.getString(R.string.limits_exhausted_short), critical = true)
        return out
    }

    private fun capLabel(b: ProviderBalance): Int = when {
        !b.keyCap -> R.string.limits_cap_budget
        b.capPeriod == CapPeriod.DAILY -> R.string.limits_cap_daily
        b.capPeriod == CapPeriod.WEEKLY -> R.string.limits_cap_weekly
        b.capPeriod == CapPeriod.MONTHLY -> R.string.limits_cap_monthly
        else -> R.string.limits_cap_plain
    }

    /** Why the balance couldn't be read: "Couldn't reach OpenRouter", "OpenRouter refused the key". */
    fun problem(context: Context, p: BalanceProblem, name: String): String = context.getString(
        when (p) {
            BalanceProblem.OFFLINE -> R.string.limits_problem_offline
            BalanceProblem.KEY_REFUSED -> R.string.limits_problem_key
            BalanceProblem.UNREADABLE -> R.string.limits_problem_unreadable
            BalanceProblem.NO_KEY -> R.string.limits_problem_no_key
            BalanceProblem.UNCONFIRMED -> R.string.limits_problem_unconfirmed
            BalanceProblem.FAILED -> R.string.limits_problem_failed
        },
        name,
    )

    /** Each rate limit the last response stated: "Requests" → "59 of 60 left · resets 9:39". */
    fun rateLines(context: Context, r: RateLimitReading, now: Long): List<BalanceLine> = r.counters.map { (kind, c) ->
        val label = context.getString(
            when (kind) {
                RateLimitReading.Kind.REQUESTS -> R.string.limits_rate_requests
                RateLimitReading.Kind.TOKENS -> R.string.limits_rate_tokens
                RateLimitReading.Kind.INPUT_TOKENS -> R.string.limits_rate_input
                RateLimitReading.Kind.OUTPUT_TOKENS -> R.string.limits_rate_output
            },
        )
        // Once its reset has passed, the old share is no longer true: no meter.
        BalanceLine(label, counter(context, c, now), c.leftShare?.takeIf { c.resetsAt?.let { at -> at > now } ?: true }?.let { (1 - it).toFloat() })
    }

    private fun counter(context: Context, c: LimitCounter, now: Long): String {
        val res = context.resources
        val left = when {
            c.remaining != null && c.limit != null -> res.getString(R.string.limits_rate_left_of, compactCount(res, c.remaining ?: 0), compactCount(res, c.limit ?: 0))
            c.remaining != null -> res.getString(R.string.limits_rate_left, compactCount(res, c.remaining ?: 0))
            else -> res.getString(R.string.limits_rate_limit, compactCount(res, c.limit ?: 0))
        }
        val resets = c.resetsAt?.let { at -> if (at <= now) res.getString(R.string.limits_has_reset) else res.getString(R.string.limits_resets, LimitWords.resetTime(context, at, now)) }
        return listOfNotNull(left, resets).joinToString(" · ")
    }
}
