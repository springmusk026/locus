package dev.locus.core.data.attention

import android.content.Context
import android.graphics.Paint
import android.util.TypedValue
import dev.locus.core.agent.showsAsWritten

/**
 * Whether a notification that pops up shows a text whole. It and the closed notification give the text one line, with the
 * buttons under it; only opening it shows the rest. So Allow stands under a text only when that one line holds it
 * (docs/design/needs-you.md, "What a notification may answer").
 */
internal object NotificationLine {

    fun holds(context: Context, text: String): Boolean {
        val metrics = context.resources.displayMetrics
        val config = context.resources.configuration
        val room = (minOf(config.smallestScreenWidthDp, WIDEST_DP) - AROUND_DP) * metrics.density
        val paint = Paint().apply { textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TEXT_SP, metrics) }
        return holds(text, room, paint::measureText)
    }

    /** [text] is one line no wider than [room], with nothing in it that a notification can't show ([showsAsWritten]). */
    internal fun holds(text: String, room: Float, width: (String) -> Float): Boolean = text.isNotBlank() && '\n' !in text && showsAsWritten(text) && width(text) <= room

    /** A pop-up is no wider than this, also on a tablet. */
    private const val WIDEST_DP = 412

    /** The icon, the arrow that opens it and the margins, on the phones with the widest ones. */
    private const val AROUND_DP = 160
    private const val TEXT_SP = 14f
}
