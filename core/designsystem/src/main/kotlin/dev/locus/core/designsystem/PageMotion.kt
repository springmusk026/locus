package dev.locus.core.designsystem

import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith

/**
 * Moving between pages, built from [Motion]: the app's screens (Nav3's transitions in `MainActivity`)
 * and the pages inside a screen (Settings, Onboarding's steps, Workspace's folders, Activity's scope) move
 * the same way ([rememberPredictivePages], [PredictivePages]).
 *
 * Going back is also what the predictive back gesture shows while the finger moves: the page shrinks a
 * little and slides towards the edge as the one under it comes in, so a peek shows where back leads
 * before the user lets go (docs/design/design-system.md, "Page motion").
 */
object PageMotion {
    /** How far a page travels, as a share of the width: enough to read as a direction, not a full slide. */
    private const val TRAVEL = 5

    /** How small the page being left gets as back completes. */
    const val PEEK_SCALE = 0.9f

    /** A page opening over the current one: from the end, the left in a right-to-left [layout]. */
    fun forward(layout: LayoutDirection): ContentTransform =
        (slideInHorizontally(Motion.standard()) { travel(it, layout) } + fadeIn(Motion.standard())) togetherWith
            (slideOutHorizontally(Motion.standard()) { -travel(it, layout) } + fadeOut(Motion.quick()))

    /** Back to the page underneath; the predictive back gesture seeks through this. */
    fun back(layout: LayoutDirection): ContentTransform =
        (slideInHorizontally(Motion.standard()) { -travel(it, layout) } + fadeIn(Motion.standard())) togetherWith
            (slideOutHorizontally(Motion.standard()) { travel(it, layout) } + scaleOut(Motion.standard(), targetScale = PEEK_SCALE) + fadeOut(Motion.standard()))

    /** From a page at depth [initial] to one at [target]: [back] when it's shallower, else [forward]. */
    fun byDepth(initial: Int, target: Int, layout: LayoutDirection): ContentTransform = if (target < initial) back(layout) else forward(layout)

    /** Towards the end by a share of [width]; the slides are in pixels from the left, which don't mirror by themselves. */
    internal fun travel(width: Int, layout: LayoutDirection): Int = (width / TRAVEL).let { if (layout == LayoutDirection.Rtl) -it else it }
}
