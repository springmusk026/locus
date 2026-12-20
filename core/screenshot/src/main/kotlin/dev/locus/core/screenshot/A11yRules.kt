package dev.locus.core.screenshot

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.math.roundToInt

/**
 * The render guard's accessibility rules (issue #665), on a window's merged semantics tree: the stops
 * TalkBack and Switch Access actually land on. A control is a node with a click, a long-click or a
 * toggle state; hidden nodes, nodes that take no room on screen and the tap boxes of links inside text
 * (left out of the accessibility tree by Compose, read through their text) are left out.
 *
 * - `touch-target`: a control whose touch area is under 48×48dp. The area is the control's own size or,
 *   when larger, its layout's: `Modifier.minimumInteractiveComponentSize()` (Material's buttons, icon
 *   buttons, checkboxes, switches) reserves 48dp around a smaller control. `SemanticsNode.touchBoundsInRoot`
 *   isn't used: Compose pads every clickable to the minimum touch size there, overlapping neighbours or not,
 *   so it never comes out under 48dp.
 * - `unlabeled-control`: a control with nothing to read out: no text, editable text, content description
 *   or state description, its merged children's included. A text field counts its label and placeholder.
 * - `duplicate-click-bounds`: two controls with identical bounds, a clickable inside a clickable that read
 *   the same place twice (#544). One finding per set of bounds.
 */
object A11yRules {

    const val TOUCH_TARGET = "touch-target"
    const val UNLABELED = "unlabeled-control"
    const val DUPLICATE_BOUNDS = "duplicate-click-bounds"

    /** Rules a baseline never holds (docs/design/design-system.md): their findings are fixed or allowlisted. */
    val UNBASELINED = setOf(TOUCH_TARGET, UNLABELED, DUPLICATE_BOUNDS)

    /** Android's minimum touch target, in dp. */
    const val MIN_TARGET_DP = 48f

    /** Rounding: a 47.6dp target is a 48dp one laid out on a fractional pixel. */
    const val SLACK_DP = 0.5f

    /** Findings in [root], the merged semantics root of one window (`semanticsOwner.rootSemanticsNode`). */
    fun inspect(shot: String, root: SemanticsNode): List<RenderGuard.Finding> {
        val controls = ArrayList<SemanticsNode>()
        collect(root, controls)
        val window = root.boundsInRoot
        return controls.filterNot { TouchArea.cutByWindow(it, window) }.mapNotNull { touchTarget(shot, it) } +
            controls.mapNotNull { unlabeled(shot, it) } +
            duplicates(shot, controls)
    }

    private fun collect(node: SemanticsNode, out: MutableList<SemanticsNode>) {
        if (SemanticsProperties.HideFromAccessibility in node.config) return
        // A link inside a paragraph: Compose leaves its tap box out of the accessibility tree
        // (`isAccessibilityIgnoredLink`) and TalkBack reads and opens it through the paragraph's text.
        if (SemanticsProperties.LinkTestMarker in node.config) return
        if (isControl(node.config) && onScreen(node)) out += node
        node.children.forEach { collect(it, out) }
    }

    private fun isControl(config: SemanticsConfiguration) =
        SemanticsActions.OnClick in config || SemanticsActions.OnLongClick in config || SemanticsProperties.ToggleableState in config

    private fun onScreen(node: SemanticsNode): Boolean {
        val box = node.boundsInRoot
        return node.layoutInfo.isPlaced && box.width > 0f && box.height > 0f
    }

    private fun touchTarget(shot: String, node: SemanticsNode): RenderGuard.Finding? {
        val density = node.layoutInfo.density.density
        val min = (MIN_TARGET_DP - SLACK_DP) * density
        val (width, height) = TouchArea.of(node, MIN_TARGET_DP * density, min)
        if (width >= min && height >= min) return null
        return RenderGuard.Finding(
            TOUCH_TARGET,
            shot,
            "${describe(node)} is ${(width / density).roundToInt()}×${(height / density).roundToInt()}dp, under 48×48dp",
            control = name(node),
        )
    }

    private fun unlabeled(shot: String, node: SemanticsNode): RenderGuard.Finding? {
        // A text field's label and placeholder can sit in children of their own.
        val labelled = hasLabel(node.config) || (SemanticsActions.SetText in node.config && node.children.any { hasLabel(it.config) })
        return if (labelled) null else RenderGuard.Finding(UNLABELED, shot, "${describe(node)} has no text, content description or state description", control = name(node))
    }

    private fun hasLabel(config: SemanticsConfiguration): Boolean =
        config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.isNotBlank() } ||
            !config.getOrNull(SemanticsProperties.EditableText)?.text.isNullOrBlank() ||
            config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.isNotBlank() } ||
            !config.getOrNull(SemanticsProperties.StateDescription).isNullOrBlank()

    private fun duplicates(shot: String, controls: List<SemanticsNode>): List<RenderGuard.Finding> =
        controls.filter { SemanticsActions.OnClick in it.config || SemanticsActions.OnLongClick in it.config }
            .groupBy { with(it.boundsInRoot) { listOf(left, top, right, bottom).map(Float::roundToInt) } }
            .filterValues { it.size > 1 }
            .map { (box, nodes) ->
                RenderGuard.Finding(
                    DUPLICATE_BOUNDS,
                    shot,
                    "${nodes.size} controls share the bounds $box: ${nodes.joinToString { describe(it) }}",
                    control = nodes.joinToString(" | ") { name(it) },
                )
            }

    /**
     * What a person would call the control: its text, content description or test tag. An unnamed one is
     * named by what it holds, "around Drag handle", so the report and the allowlist can tell it apart.
     */
    private fun name(node: SemanticsNode): String =
        ownName(node.config) ?: node.children.firstNotNullOfOrNull { child -> ownName(child.config) }?.let { "around $it" } ?: "(unnamed)"

    private fun ownName(c: SemanticsConfiguration): String? =
        c.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }?.takeIf { it.isNotBlank() }
            ?: c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")?.takeIf { it.isNotBlank() }
            ?: c.getOrNull(SemanticsProperties.TestTag)?.takeIf { it.isNotBlank() }

    private fun describe(node: SemanticsNode): String {
        val role = node.config.getOrNull(SemanticsProperties.Role)?.toString() ?: "control"
        val box = node.boundsInRoot
        val label = name(node).take(LABEL_CHARS)
        return "$role \"$label\" at ${box.left.roundToInt()},${box.top.roundToInt()}"
    }

    private const val LABEL_CHARS = 60
}
