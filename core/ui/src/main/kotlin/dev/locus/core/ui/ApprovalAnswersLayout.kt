package dev.locus.core.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import dev.locus.core.designsystem.Spacing

/**
 * Details at the start, Deny and Allow at the end, in one row when all three fit at their natural width; otherwise
 * (a large font, or a long translation such as "Detalles · Denegar · Permitir ▾" on a narrow phone) stacked full
 * width, Allow first, so no label ever breaks inside its button. Top-aligned: every answer is a 48dp row, and a
 * preview's menu, drawn in place under Allow, leaves the rest put.
 */
@Composable
fun AnswersLayout(
    deny: @Composable () -> Unit,
    allow: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    stack: Boolean = largeFont(),
    details: @Composable () -> Unit = { Spacer(Modifier) },
) {
    Layout(contents = listOf(details, deny, allow), modifier = modifier) { (detailsPart, denyPart, allowPart), constraints ->
        val (d, n, a) = Triple(detailsPart.first(), denyPart.first(), allowPart.first())
        val width = constraints.maxWidth
        val gap = Spacing.sm.roundToPx()
        val need = d.maxIntrinsicWidth(Constraints.Infinity) + n.maxIntrinsicWidth(Constraints.Infinity) + a.maxIntrinsicWidth(Constraints.Infinity) + 2 * gap
        if (constraints.hasBoundedWidth && (stack || need > width)) {
            val full = Constraints.fixedWidth(width)
            val (ap, np) = a.measure(full) to n.measure(full)
            val dp = d.measure(Constraints(maxWidth = width))
            val small = Spacing.xs.roundToPx()
            layout(width, ap.height + np.height + dp.height + 2 * small) {
                ap.placeRelative(0, 0)
                np.placeRelative(0, ap.height + small)
                dp.placeRelative(0, ap.height + np.height + 2 * small)
            }
        } else {
            val loose = Constraints(maxWidth = width)
            val (dp, np) = d.measure(loose) to n.measure(loose)
            val ap = a.measure(loose)
            val rowWidth = if (constraints.hasBoundedWidth) width else dp.width + np.width + ap.width + 2 * gap
            layout(rowWidth, maxOf(dp.height, np.height, ap.height)) {
                dp.placeRelative(0, 0)
                ap.placeRelative(rowWidth - ap.width, 0)
                np.placeRelative(rowWidth - ap.width - gap - np.width, 0)
            }
        }
    }
}
