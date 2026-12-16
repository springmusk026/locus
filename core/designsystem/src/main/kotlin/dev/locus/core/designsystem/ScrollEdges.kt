package dev.locus.core.designsystem

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.Dp

/** How wide the fade is at an edge that has more beyond it. */
val ScrollEdgeFade = Spacing.xl

/**
 * Shows that content scrolls sideways: the side with more beyond it fades out, so a cut table or code line reads as
 * "there's more this way" rather than as the end. Put it before `horizontalScroll(state)` so it fades the viewport.
 */
fun Modifier.horizontalScrollEdges(state: ScrollState, fade: Dp = ScrollEdgeFade): Modifier =
    graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
        drawContent()
        val w = fade.toPx().coerceAtMost(size.width / 2)
        if (state.canScrollBackward) fadeEdge(0f, w, Color.Transparent, Color.Black) // design-exception: an alpha mask, not a colour
        if (state.canScrollForward) fadeEdge(size.width - w, w, Color.Black, Color.Transparent) // design-exception: an alpha mask, not a colour
    }

private fun ContentDrawScope.fadeEdge(left: Float, width: Float, from: Color, to: Color) {
    drawRect(
        Brush.horizontalGradient(listOf(from, to), startX = left, endX = left + width),
        topLeft = Offset(left, 0f),
        size = Size(width, size.height),
        blendMode = BlendMode.DstIn,
    )
}
