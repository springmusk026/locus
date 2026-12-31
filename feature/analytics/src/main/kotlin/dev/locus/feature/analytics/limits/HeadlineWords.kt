package dev.locus.feature.analytics.limits

import android.content.Context
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.designsystem.Tone
import dev.locus.feature.analytics.R

/** The words of Usage & limits' top card, which has a label over the name; the widget's one line is [LimitWords.headline]. */
internal object HeadlineWords {
    private const val DAY_MS = 86_400_000L

    /** What the page's top card says over the name: that the limit is reached, or close; null for one that's neither. */
    fun label(context: Context, h: LimitHeadline): String? = when (LimitWords.headlineTone(h)) {
        Tone.Critical -> context.getString(if (h is LimitHeadline.Balance) R.string.limits_exhausted_short else R.string.limits_reached_short)
        Tone.Caution -> context.getString(R.string.limits_headline_label)
        else -> null
    }

    /**
     * What it says under the name. Once a limit is reached the label has said so, so this is which one and when it works
     * again ("Weekly · Works again on Sat 9:05"), or null when nothing is known; until then it's [LimitWords.headlineState].
     */
    fun line(context: Context, h: LimitHeadline, now: Long): String? {
        if (LimitWords.headlineTone(h) != Tone.Critical) return LimitWords.headlineState(context, h, now)
        val (what, at) = when (h) {
            is LimitHeadline.Window -> LimitWords.windowLabel(context, h.window) to h.window.resetsAt
            is LimitHeadline.Cap -> context.getString(R.string.limits_cap_left, LimitWords.money(context, h.left), LimitWords.money(context, h.cap)) to h.resetsAt
            is LimitHeadline.Balance -> context.getString(R.string.limits_balance, LimitWords.money(context, h.left)) to null
            is LimitHeadline.Reached -> null to h.resetsAt
        }
        val again = at?.takeIf { it > now }?.let { context.getString(if (it - now < DAY_MS) R.string.limits_works_again_at else R.string.limits_works_again_on, LimitWords.resetTime(context, it, now)) }
        return listOfNotNull(what, again).joinToString(" · ").ifEmpty { null }
    }
}
