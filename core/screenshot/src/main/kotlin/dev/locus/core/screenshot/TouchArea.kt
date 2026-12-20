package dev.locus.core.screenshot

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.toSize

/** How big a control's touch area is, for [A11yRules]' `touch-target` rule. */
internal object TouchArea {

    /**
     * The touch area of [node], in pixels: its own layout, or the [target] that Material's
     * `minimumInteractiveComponentSize()` reserves around it, whichever is larger. A reserved area counts once it
     * is at least [enough] on both sides.
     */
    fun of(node: SemanticsNode, target: Float, enough: Float): Size {
        val own = Size(maxOf(node.size.width, node.layoutInfo.width).toFloat(), maxOf(node.size.height, node.layoutInfo.height).toFloat())
        val padded = paddedArea(node, own, target, enough)
        return Size(maxOf(own.width, padded.width), maxOf(own.height, padded.height))
    }

    /**
     * Whether [node] was squeezed by the end of the render's window, not by its own layout: a row at the
     * bottom of a short render gets only the height left (2dp), which a phone's scrolling list never does.
     * It reaches the window's edge, or its text ran out of height.
     */
    fun cutByWindow(node: SemanticsNode, window: Rect): Boolean {
        val box = node.boundsInRoot
        if (box.bottom >= window.bottom - 1f || box.right >= window.right - 1f) return true
        val layouts = ArrayList<TextLayoutResult>()
        val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
        return action != null && action(layouts) && layouts.any { it.size.height + 1f < it.multiParagraph.height }
    }

    /**
     * The touch area Material's `minimumInteractiveComponentSize()` reserves for [node] on a layout around
     * it: the 48dp Compose extends a smaller control's touches to, cut to that layout. A split button's
     * 40dp halves sit in one 48dp row this way. [Size.Zero] when no layout near it reserves any. A button's own
     * modifier can be switched off (LocalMinimumInteractiveComponentSize unset, as in a split button's halves):
     * then it reserves less than [enough], and the one further out counts.
     */
    private fun paddedArea(node: SemanticsNode, own: Size, target: Float, enough: Float): Size {
        var info: LayoutInfo? = node.layoutInfo
        var reserved: Rect? = null
        var level = 0
        while (info != null && reserved == null && level++ <= RESERVING_ANCESTORS) {
            reserved = info.getModifierInfo()
                .filter { it.modifier.javaClass.simpleName.startsWith(MINIMUM_INTERACTIVE) && it.coordinates.isAttached }
                .map { Rect(it.coordinates.positionInRoot(), it.coordinates.size.toSize()) }
                .firstOrNull { it.width >= enough && it.height >= enough }
            info = info.parentInfo
        }
        if (reserved == null) return Size.Zero
        val center = Rect(node.positionInRoot, own).center
        val wanted = around(center, maxOf(own.width, target), maxOf(own.height, target))
        return wanted.intersect(reserved).takeIf { it.width > 0f && it.height > 0f }?.size ?: Size.Zero
    }

    private fun around(center: Offset, width: Float, height: Float) = Rect(center.x - width / 2, center.y - height / 2, center.x + width / 2, center.y + height / 2)

    /** How far up the layouts a reserved touch area is looked for: a button's own, its row's, the row's box. */
    private const val RESERVING_ANCESTORS = 3

    /** Material's `minimumInteractiveComponentSize()` modifiers are named so (`MinimumInteractiveModifier`). */
    private const val MINIMUM_INTERACTIVE = "MinimumInteractive"
}
