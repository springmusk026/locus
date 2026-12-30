package dev.locus.core.designsystem

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.ToggleButtonShapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Pieces that belong together sit 2dp apart: round where the group ends, nearly square where two meet.

/** Piece [index] of [count] stacked ones, [corner] round at the group's ends. */
fun joinedShape(index: Int, count: Int, corner: Dp = Radius.joined): Shape {
    val top = if (index == 0) corner else Radius.seam
    val bottom = if (index == count - 1) corner else Radius.seam
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

/** Piece [index] of [count] side by side, the first at the start of the line. */
internal fun joinedShapeAcross(index: Int, count: Int, corner: Dp = Radius.joined): Shape {
    val start = if (index == 0) corner else Radius.seam
    val end = if (index == count - 1) corner else Radius.seam
    return RoundedCornerShape(topStart = start, bottomStart = start, topEnd = end, bottomEnd = end)
}

/**
 * One piece of a joined list, with the seam above it. [JoinedList] and [joinedItems] place pieces themselves; call this
 * for a lazy list whose pieces differ. [color] is a card, `secondaryContainer` for offers, or a [Tone.fill] for a state.
 */
@Composable
fun JoinedPiece(
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    color: Color = Locus.colors.card,
    corner: Dp = Radius.joined,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier.padding(top = if (index == 0) 0.dp else Spacing.xxs).fillMaxWidth(),
        shape = joinedShape(index, count, corner),
        color = color,
        contentColor = MaterialTheme.colorScheme.onSurface,
        content = content,
    )
}

/** What a [JoinedList] is made of: call [piece] for each, usually with one [ListRow]. */
class JoinedListScope internal constructor() {
    internal class Piece(val color: (@Composable () -> Color)?, val content: @Composable () -> Unit)

    internal val pieces = mutableListOf<Piece>()

    /** The next piece; [color] when it isn't the list's (`{ Tone.Live.fill() }`). */
    fun piece(color: (@Composable () -> Color)? = null, content: @Composable () -> Unit) {
        pieces += Piece(color, content)
    }
}

/**
 * A list of joined pieces: a group of rows, settings or files. It replaces [CardGroup] with its [GroupDivider]s. [color] is
 * every piece's unless one says its own. [content] only names the pieces (it isn't composable; what's in a piece is). For a
 * long or changing list use [joinedItems] in a lazy one.
 */
@Composable
fun JoinedList(modifier: Modifier = Modifier, color: Color = Locus.colors.card, content: JoinedListScope.() -> Unit) {
    val pieces = JoinedListScope().apply(content).pieces
    Column(modifier.fillMaxWidth()) {
        pieces.forEachIndexed { i, piece -> JoinedPiece(i, pieces.size, color = piece.color?.invoke() ?: color, content = piece.content) }
    }
}

/** [JoinedList] in a lazy list, a piece per item; it replaces `cardSegment`. Pieces move to their new place when the list changes. */
fun <T> LazyListScope.joinedItems(items: List<T>, key: (T) -> Any, color: @Composable (T) -> Color = { Locus.colors.card }, item: @Composable (T) -> Unit) =
    itemsIndexed(items, key = { _, each -> key(each) }, contentType = { _, _ -> "joined" }) { i, each ->
        JoinedPiece(i, items.size, Modifier.animateItem(), color(each)) { item(each) }
    }

/** A door or tab of a [JoinedBar]. [description] is what TalkBack says ("Tasks, 3 scheduled"); [attention] marks it with a dot, which [description] says too. */
@Immutable
data class JoinedDoor(val label: String, val icon: ImageVector, val description: String, val attention: Boolean = false, val onClick: () -> Unit)

/**
 * The app's places in one joined bar in the accent's colour: Home's Library, Tasks, Workspace, Activity, Insights. Each
 * door's share follows its label, so the longest is whole on a narrow phone. At a large font the doors stack as a list.
 *
 * With [selected] they are the tabs of one page (Library's kinds): the open one is solid, names wider than the window
 * scroll, and a short window leaves the icons out. At a large font one row names the open tab and opens the others, as a
 * [ChoiceRow]; [label] is what TalkBack calls the choice.
 */
@Composable
fun JoinedBar(doors: List<JoinedDoor>, modifier: Modifier = Modifier, selected: Int? = null, label: String = "") = when {
    selected == null -> Doors(doors, modifier)
    // The open one only by its name, which then fits: what it needs is on its page.
    isLargeFont() -> ChoiceRow(label, doors.mapIndexed { i, d -> if (i == selected) d.label else d.description }, selected, { doors[it].onClick() }, modifier)
    else -> Tabs(doors, selected, modifier)
}

@Composable
private fun Doors(doors: List<JoinedDoor>, modifier: Modifier = Modifier) {
    if (isLargeFont()) {
        Column(modifier.fillMaxWidth()) {
            doors.forEachIndexed { i, d ->
                JoinedPiece(i, doors.size, color = MaterialTheme.colorScheme.primaryContainer) {
                    ListRow(d.label, Modifier.semantics { contentDescription = d.description }, leading = { DoorIcon(d) }, onClick = d.onClick)
                }
            }
        }
        return
    }
    val measurer = rememberTextMeasurer()
    val style = LocusType.chip
    val room = with(LocalDensity.current) { Spacing.lg.toPx() }
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        doors.forEachIndexed { i, d ->
            Surface(
                Modifier.weight(measurer.measure(d.label, style, maxLines = 1).size.width + room).fillMaxHeight(),
                shape = joinedShapeAcross(i, doors.size),
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Column(
                    Modifier.clickable(role = Role.Button, onClick = d.onClick).semantics(mergeDescendants = true) { contentDescription = d.description }.heightIn(min = Sizes.door),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    DoorIcon(d)
                    Text(d.label, Modifier.padding(top = Spacing.xs), style = style, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun DoorIcon(door: JoinedDoor) = Box {
    Icon(door.icon, contentDescription = null, modifier = Modifier.size(IconSize.large))
    if (door.attention) StatusDot(Tone.Caution, Modifier.align(Alignment.TopEnd).offset(x = Spacing.xs, y = -Spacing.xxs))
}

@Composable
private fun Tabs(tabs: List<JoinedDoor>, selected: Int, modifier: Modifier = Modifier) = BoxWithConstraints(modifier.fillMaxWidth()) {
    val measurer = rememberTextMeasurer()
    val short = windowIsShort()
    val density = LocalDensity.current
    val widths = tabs.map { tab ->
        val beside = if (short && tab.attention) Spacing.xs + IconSize.dot else 0.dp
        with(density) { measurer.measure(tab.label, LocusType.chip, maxLines = 1).size.width + (Spacing.xs * 2 + beside).toPx() }
    }
    val fit = widths.sum() + with(density) { (Spacing.xxs * (tabs.size - 1)).toPx() } <= constraints.maxWidth
    val across = if (fit) Modifier.fillMaxWidth() else Modifier.horizontalScroll(rememberScrollState())
    Row(across.height(IntrinsicSize.Max).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        tabs.forEachIndexed { i, tab ->
            val shapes = when (i) {
                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                tabs.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
            }
            BarTab(tab, i == selected, shapes, withIcon = !short, (if (fit) Modifier.weight(widths[i]) else Modifier).fillMaxHeight())
        }
    }
}

@Composable
private fun BarTab(tab: JoinedDoor, chosen: Boolean, shapes: ToggleButtonShapes, withIcon: Boolean, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    ToggleButton(
        checked = chosen,
        onCheckedChange = { if (!chosen) tab.onClick() },
        modifier = modifier.heightIn(min = if (withIcon) Sizes.door else Sizes.touchTarget).semantics {
            role = Role.Tab
            selected = chosen
            contentDescription = tab.description
        },
        shapes = shapes,
        colors = ToggleButtonDefaults.colors(
            containerColor = scheme.primaryContainer, contentColor = scheme.onPrimaryContainer,
            checkedContainerColor = scheme.primary, checkedContentColor = scheme.onPrimary,
        ),
        contentPadding = PaddingValues(Spacing.xs),
    ) {
        // On a surface of its own, so the dot is as clear on the open tab as on the others.
        val dot = @Composable { if (tab.attention) Badge(containerColor = scheme.surface) { StatusDot(Tone.Caution) } }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            if (withIcon) BadgedBox({ dot() }) { Icon(tab.icon, contentDescription = null, modifier = Modifier.size(IconSize.large)) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(tab.label, style = LocusType.chip, maxLines = 1, softWrap = false)
                if (!withIcon) dot()
            }
        }
    }
}
