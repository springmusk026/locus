package dev.locus.feature.chat

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import dev.locus.core.designsystem.Sizes

/**
 * A line under a chat's title that opens something (the project chip, where the chat runs, the Temporary marker).
 * [clickable] gets a [Sizes.touchTarget]-tall touch area while the line keeps its own height, so the header keeps
 * its height and the line stays where it is. The extra height reaches up over the title above the line, which
 * isn't a control, so the touch area stays inside the bar.
 */
internal fun Modifier.headerLineTarget(clickable: Modifier): Modifier =
    layout { measurable, constraints ->
        // The clickable's box, the touch area: the line, and above it the reach it needs to be 48dp tall.
        val target = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
        val reach = target[Reach].takeIf { it != AlignmentLine.Unspecified } ?: 0
        val height = (target.height - reach).coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(target.width, height) { target.place(0, -reach) }
    }
        .then(clickable)
        .layout { measurable, constraints ->
            val line = measurable.measure(constraints.copy(minHeight = 0))
            val reach = (Sizes.touchTarget.roundToPx() - line.height).coerceAtLeast(0)
            layout(line.width, line.height + reach, mapOf(Reach to reach)) { line.place(0, reach) }
        }

/** How far the touch area reaches above the line it opens from. */
private val Reach = HorizontalAlignmentLine(::minOf)
