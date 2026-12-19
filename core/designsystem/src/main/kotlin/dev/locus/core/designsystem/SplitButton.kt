package dev.locus.core.designsystem

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp

/** One choice in a [LocusSplitButton]'s menu. [label] may set part of it in [InlineCode] ("Always allow `npm test …`"). */
@Immutable
data class SplitButtonItem(val label: AnnotatedString, val onClick: () -> Unit)

/**
 * One filled control with a main action and a menu of variations of it: `Allow | ▾` on the approval card, where
 * the menu says how far the allow reaches ("Allow in this chat", "Always allow `npm test …`"). Drawn as Material 3's
 * split button: a leading [label] button and a trailing chevron [Spacing.xxs] apart, the outer corners fully round,
 * the inner ones small. With no [items] it is a plain filled button.
 *
 * Each half is its own button for TalkBack, a keyboard, D-pad and switch access, with a 48dp target. The chevron is
 * named by [menuLabel] ("More ways to allow"), says whether its menu is expanded or collapsed and has the expand or
 * collapse action; Enter or Space on it opens the menu, whose items are focusable, and Escape or Back closes it. Picking an item
 * closes the menu, then runs the item. [enabled] false greys both halves and the menu can't open.
 *
 * [expanded] and [onExpandedChange] hoist the menu's state (a screenshot shows it open); left null, the button keeps
 * its own. Stretched (`Modifier.fillMaxWidth()`), the leading half takes the width the chevron leaves. In a preview or
 * screenshot (`LocalInspectionMode`), which can't draw a popup window, the open menu is drawn in place under the button.
 */
@Composable
fun LocusSplitButton(
    label: String,
    onClick: () -> Unit,
    menuLabel: String,
    modifier: Modifier = Modifier,
    items: List<SplitButtonItem> = emptyList(),
    expanded: Boolean? = null,
    onExpandedChange: (Boolean) -> Unit = {},
    enabled: Boolean = true,
) {
    if (items.isEmpty()) {
        Button(onClick = onClick, modifier = modifier, enabled = enabled) { Text(label, textAlign = TextAlign.Center) }
        return
    }
    var own by remember { mutableStateOf(false) }
    val open = (expanded ?: own) && enabled
    val setOpen: (Boolean) -> Unit = { value ->
        if (expanded == null) own = value
        onExpandedChange(value)
    }
    // Turned off while open: the menu closes for good, rather than coming back when it's turned on again.
    LaunchedEffect(enabled) { if (!enabled && (expanded ?: own)) setOpen(false) }
    val pick: (SplitButtonItem) -> Unit = { item ->
        setOpen(false)
        item.onClick()
    }
    // A preview or screenshot can't draw the menu's popup window, so there it opens in place, under the button.
    val inPlace = LocalInspectionMode.current
    Layout(
        contents = listOf(
            {
                // The halves' visuals are Material's 40dp; this box keeps the 48dp touch row they extend into, so each
                // half still has a 48dp target while both draw the same height (the chevron matches a label that wraps).
                // Stretched by the caller, the row gets the width, and the label takes what the chevron leaves.
                Box(Modifier.minimumInteractiveComponentSize(), propagateMinConstraints = true) {
                    SplitHalves(label, onClick, open, enabled, menuLabel, onToggle = { setOpen(!open) })
                    if (!inPlace) DropdownMenu(expanded = open, onDismissRequest = { setOpen(false) }) { SplitMenuItems(items, pick) }
                }
            },
            { if (inPlace && open) SplitMenuInPlace(items, pick) },
        ),
        modifier = modifier,
    ) { (button, menu), constraints ->
        val shown = button.first().measure(constraints)
        // As wide as its items want (at most Material's 280dp), as the popup is, not only the button's width.
        val below = menu.firstOrNull()?.measure(Constraints())
        layout(shown.width, shown.height + (below?.height ?: 0)) {
            shown.placeRelative(0, 0)
            // Under the button, its end edge on the button's, as the popup opens from a button at the end of a row.
            below?.placeRelative(shown.width - below.width, shown.height)
        }
    }
}

/** The two halves side by side, [Spacing.xxs] apart: the label button and the chevron. */
@Composable
private fun SplitHalves(label: String, onClick: () -> Unit, open: Boolean, enabled: Boolean, menuLabel: String, onToggle: () -> Unit) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(
            Modifier.width(IntrinsicSize.Max).height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onClick,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                enabled = enabled,
                shape = LeadingShape,
                contentPadding = LeadingPadding,
            ) { Text(label, textAlign = TextAlign.Center) }
            SplitChevron(open, enabled, menuLabel, onToggle)
        }
    }
}

/** The menu's items; each reads its whole text. */
@Composable
private fun SplitMenuItems(items: List<SplitButtonItem>, onPick: (SplitButtonItem) -> Unit) {
    // Room above and below, so items that wrap at a large font still read as separate choices.
    items.forEach { item -> DropdownMenuItem(text = { Text(item.label) }, onClick = { onPick(item) }, contentPadding = ItemPadding) }
}

/** The open menu drawn as Material's `DropdownMenu` draws its popup: for previews and screenshots only. */
@Composable
private fun SplitMenuInPlace(items: List<SplitButtonItem>, onPick: (SplitButtonItem) -> Unit) {
    Surface(
        Modifier.padding(top = Spacing.xs),
        shape = MenuDefaults.shape,
        color = MenuDefaults.containerColor,
        tonalElevation = MenuDefaults.TonalElevation,
        shadowElevation = MenuDefaults.ShadowElevation,
    ) {
        Column(Modifier.width(IntrinsicSize.Max).padding(vertical = Spacing.sm)) { SplitMenuItems(items, onPick) }
    }
}

/** The trailing half: a chevron that turns up while the menu is open. */
@Composable
private fun SplitChevron(open: Boolean, enabled: Boolean, menuLabel: String, onToggle: () -> Unit) {
    val state = stringResource(if (open) R.string.common_expanded else R.string.common_collapsed)
    val turn by animateFloatAsState(if (open) CHEVRON_UP else CHEVRON_DOWN)
    Button(
        onClick = onToggle,
        modifier = Modifier
            .width(Sizes.touchTarget)
            .fillMaxHeight()
            .semantics {
                contentDescription = menuLabel
                stateDescription = state
                if (enabled) {
                    if (open) collapse { onToggle(); true } else expand { onToggle(); true }
                }
            },
        enabled = enabled,
        shape = TrailingShape,
        contentPadding = PaddingValues(),
    ) {
        Icon(LocusIcons.Disclosure, contentDescription = null, modifier = Modifier.size(IconSize.medium).rotate(turn))
    }
}

/** Material 3's split button: the corners where the halves meet are small, so they read as one control. */
private val InnerCorner = CornerSize(Spacing.xs)
private val OuterCorner = CornerSize(percent = 50)
private val LeadingShape = RoundedCornerShape(topStart = OuterCorner, bottomStart = OuterCorner, topEnd = InnerCorner, bottomEnd = InnerCorner)
private val TrailingShape = RoundedCornerShape(topStart = InnerCorner, bottomStart = InnerCorner, topEnd = OuterCorner, bottomEnd = OuterCorner)

/** Material's menu item padding, with room above and below for a label that wraps. */
private val ItemPadding = PaddingValues(horizontal = Spacing.md, vertical = Spacing.sm)

/** Material's split button padding: a little less towards the chevron than at the outer edge. */
private val LeadingPadding = PaddingValues(start = Spacing.lg, end = Spacing.md, top = Spacing.sm, bottom = Spacing.sm)

/** [LocusIcons.Disclosure] points to the end; turned, it points down (closed) or up (open), in either direction of reading. */
private const val CHEVRON_DOWN = 90f
private const val CHEVRON_UP = 270f
