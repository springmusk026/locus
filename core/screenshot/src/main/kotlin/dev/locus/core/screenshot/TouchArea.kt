package dev.locus.core.screenshot

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.toSize

/** How big a control's touch area is, for [A11yRules]' `touch-target` rule. */
internal object TouchArea {

    /** The sides on which the render's window squeezed a control ([squeezedByWindow]). */
    data class Squeeze(val width: Boolean, val height: Boolean)

    /**
     * The touch area of [node], in pixels: the box its taps land in ([touchBox]), or the [target] that
     * Material's `minimumInteractiveComponentSize()` reserves around it, whichever is larger. A reserved area
     * counts once it is at least [enough] on both sides.
     */
    fun of(node: SemanticsNode, target: Float, enough: Float): Size {
        val box = touchBox(node)
        val padded = paddedArea(node, box, target, enough)
        return Size(maxOf(box.width, padded.width), maxOf(box.height, padded.height))
    }

    /**
     * Where taps on [node] land, in the root's pixels: the bounds of its click handler (`clickable`,
     * `toggleable`, `selectable`), or the node's own bounds when it has none of these. Padding outside the
     * handler (`Modifier.padding(8.dp).clickable {}`) makes the layout bigger but takes no taps, so it
     * doesn't count.
     */
    private fun touchBox(node: SemanticsNode): Rect =
        node.layoutInfo.getModifierInfo()
            .filter { info -> info.coordinates.isAttached && TAP_HANDLERS.any { info.modifier.javaClass.simpleName.endsWith(it) } }
            .map { Rect(it.coordinates.positionInRoot(), it.coordinates.size.toSize()) }
            .maxByOrNull { it.width * it.height }
            ?: Rect(node.positionInRoot, node.size.toSize())

    /**
     * The sides on which [node] was squeezed by the end of the render's window, not by its own layout: a row
     * at the bottom of a short render gets only the height left (2dp), which a phone's scrolling list never
     * does. A side counts when the node was laid out smaller there than it asks to be (its minimum intrinsic
     * size is larger than its size) and the squeeze comes from the window: the node, or a layout around it
     * that is squeezed on the same side too (the card a cut-off row sits in), reaches that edge of the
     * [window], its bottom or its right. A control small by its own layout, `size(32.dp)`, isn't squeezed, at
     * the edge or not; nor is one squeezed by a fixed-size box of its own. Where the node can't report
     * intrinsic sizes (it holds a lazy list), its own text running out of room on that side stands in; a layout
     * around it that can't (a `BoxWithConstraints`) counts as squeezed when it reaches the edge.
     * Text cut short proves nothing on its own: the squeeze must still reach the window's edge.
     */
    fun squeezedByWindow(node: SemanticsNode, window: Rect): Squeeze {
        val texts by lazy { textLayouts(node) }
        return Squeeze(
            width = squeezedTo(node.layoutInfo, window.right, horizontal = true) { texts.any { it.didOverflowWidth } },
            height = squeezedTo(node.layoutInfo, window.bottom, horizontal = false) { texts.any { it.didOverflowHeight } },
        )
    }

    /**
     * Whether [info] is squeezed on one side by the window: walks out through the layouts around it while each is
     * squeezed on that side, until one reaches [edge]. [ownText] stands in for [info]'s intrinsic size when it has none.
     */
    private fun squeezedTo(info: LayoutInfo, edge: Float, horizontal: Boolean, ownText: () -> Boolean): Boolean {
        var current: LayoutInfo? = info
        var first = true
        var result: Boolean? = null
        while (result == null && current != null && current.isPlaced) {
            val squeezed = squeezed(current, horizontal)
            val reachesEdge = reaches(current, edge, horizontal)
            result = when {
                // A layout around a squeezed one that can't say (a BoxWithConstraints) passes the squeeze on if it reaches the edge.
                squeezed == null && !first && reachesEdge -> true
                !(squeezed ?: (first && ownText())) -> false
                reachesEdge -> true
                else -> null
            }
            current = current.parentInfo
            first = false
        }
        return result ?: false
    }

    /** Whether [info] was laid out smaller than its minimum intrinsic size on one side; null when it can't tell. */
    private fun squeezed(info: LayoutInfo, horizontal: Boolean): Boolean? {
        val outer = outerLayout(info) as? Measurable ?: return null
        return runCatching {
            if (horizontal) outer.minIntrinsicWidth(info.height) > info.width + EDGE_PX else outer.minIntrinsicHeight(info.width) > info.height + EDGE_PX
        }.getOrNull()
    }

    /** Whether [info]'s outer bounds end at [edge] (unclipped: a layout drawn past the window reaches it too). */
    private fun reaches(info: LayoutInfo, edge: Float, horizontal: Boolean): Boolean {
        val coordinates = outerLayout(info)
        if (!coordinates.isAttached) return false
        val origin = coordinates.positionInRoot()
        val end = if (horizontal) origin.x + coordinates.size.width else origin.y + coordinates.size.height
        return end >= edge - EDGE_PX
    }

    /**
     * The outermost layout of [info], padding included: its first modifier's (a modifier is laid out by the first
     * layout modifier inside it), or the node itself when it has none.
     */
    private fun outerLayout(info: LayoutInfo) = info.getModifierInfo().firstOrNull()?.coordinates ?: info.coordinates

    private fun textLayouts(node: SemanticsNode): List<TextLayoutResult> {
        val layouts = ArrayList<TextLayoutResult>()
        val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
        return if (action != null && action(layouts)) layouts else emptyList()
    }

    /**
     * The touch area Material's `minimumInteractiveComponentSize()` reserves for [node] on a layout around
     * it: the 48dp Compose extends a smaller control's touches to, cut to that layout. A split button's
     * 40dp halves sit in one 48dp row this way. [Size.Zero] when no layout near it reserves any. A button's own
     * modifier can be switched off (LocalMinimumInteractiveComponentSize unset, as in a split button's halves):
     * then it reserves less than [enough], and the one further out counts.
     */
    private fun paddedArea(node: SemanticsNode, own: Rect, target: Float, enough: Float): Size {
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
        val wanted = around(own.center, maxOf(own.width, target), maxOf(own.height, target))
        return wanted.intersect(reserved).takeIf { it.width > 0f && it.height > 0f }?.size ?: Size.Zero
    }

    private fun around(center: Offset, width: Float, height: Float) = Rect(center.x - width / 2, center.y - height / 2, center.x + width / 2, center.y + height / 2)

    /** How far up the layouts a reserved touch area is looked for: a button's own, its row's, the row's box. */
    private const val RESERVING_ANCESTORS = 3

    /** Material's `minimumInteractiveComponentSize()` modifiers are named so (`MinimumInteractiveModifier`). */
    private const val MINIMUM_INTERACTIVE = "MinimumInteractive"

    /**
     * Foundation's click handlers, by their modifier elements' names: `clickable`, `combinedClickable`,
     * `toggleable`, `triStateToggleable`, `selectable` (Material's buttons, rows, checkboxes and switches use them).
     */
    private val TAP_HANDLERS = listOf("ClickableElement", "ToggleableElement", "SelectableElement")

    /** A pixel of rounding: a node that ends within it of the window's edge reaches it. */
    private const val EDGE_PX = 1f
}
