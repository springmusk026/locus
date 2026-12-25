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
import androidx.compose.ui.unit.LayoutDirection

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
        val sides = fadeSides(state.canScrollBackward, state.canScrollForward, layoutDirection)
        if (sides.left) fadeEdge(0f, w, Color.Transparent, Color.Black) // design-exception: an alpha mask, not a colour
        if (sides.right) fadeEdge(size.width - w, w, Color.Black, Color.Transparent) // design-exception: an alpha mask, not a colour
    }

/** [horizontalScrollEdges] for text that scrolls up and down in a box of its own: put it before `verticalScroll(state)`. */
fun Modifier.verticalScrollEdges(state: ScrollState, fade: Dp = ScrollEdgeFade): Modifier =
    graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
        drawContent()
        val h = fade.toPx().coerceAtMost(size.height / 2)
        if (state.canScrollBackward) fadeBand(0f, h, Color.Transparent, Color.Black) // design-exception: an alpha mask, not a colour
        if (state.canScrollForward) fadeBand(size.height - h, h, Color.Black, Color.Transparent) // design-exception: an alpha mask, not a colour
    }

/** Which of the viewport's physical sides fade. */
internal data class FadeSides(val left: Boolean, val right: Boolean)

/**
 * More before is at the start, more after at the end: left and right in a left-to-right layout, mirrored
 * in a right-to-left one, where `horizontalScroll` starts at the right and scrolls left.
 */
internal fun fadeSides(canScrollBackward: Boolean, canScrollForward: Boolean, direction: LayoutDirection): FadeSides =
    if (direction == LayoutDirection.Ltr) FadeSides(left = canScrollBackward, right = canScrollForward)
    else FadeSides(left = canScrollForward, right = canScrollBackward)

private fun ContentDrawScope.fadeEdge(left: Float, width: Float, from: Color, to: Color) {
    drawRect(
        Brush.horizontalGradient(listOf(from, to), startX = left, endX = left + width),
        topLeft = Offset(left, 0f),
        size = Size(width, size.height),
        blendMode = BlendMode.DstIn,
    )
}

private fun ContentDrawScope.fadeBand(top: Float, height: Float, from: Color, to: Color) {
    drawRect(
        Brush.verticalGradient(listOf(from, to), startY = top, endY = top + height),
        topLeft = Offset(0f, top),
        size = Size(size.width, height),
        blendMode = BlendMode.DstIn,
    )
}
