package dev.locus.feature.library

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusDot
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.windowIsShort

/**
 * The five kinds in one joined bar in the accent's colour, the open one solid. A dot marks a kind with something that
 * [waiting] says needs the user, and TalkBack hears how many. Each kind is as wide as its name, so the longest is whole on a
 * narrow phone; names that need more room than there is scroll. At a large font one row names the kind and opens the list.
 */
@Composable
internal fun KindBar(selected: LibraryKind, waiting: Map<LibraryKind, Int>, onSelect: (LibraryKind) -> Unit, modifier: Modifier = Modifier) {
    val kinds = LibraryKind.entries
    val spoken = kinds.map { kind ->
        val name = stringResource(kind.label)
        waiting[kind]?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.library_kind_needs_you, it, name, it) } ?: name
    }
    if (LocalDensity.current.fontScale >= LARGE_FONT) {
        // The open kind only by its name, which then fits; what it needs is the first thing on its page.
        val shown = spoken.mapIndexed { i, each -> if (kinds[i] == selected) stringResource(selected.label) else each }
        ChoiceRow(stringResource(R.string.library_kind_label), shown, kinds.indexOf(selected), { onSelect(kinds[it]) }, modifier)
        return
    }
    val short = windowIsShort()
    Filled(modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup()) {
        kinds.forEachIndexed { i, kind -> KindButton(kind, i, spoken[i], kind == selected, dot = (waiting[kind] ?: 0) > 0, withIcon = !short) { onSelect(kind) } }
    }
}

@Composable
private fun KindButton(kind: LibraryKind, index: Int, spoken: String, chosen: Boolean, dot: Boolean, withIcon: Boolean, onSelect: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    ToggleButton(
        checked = chosen,
        onCheckedChange = { if (!chosen) onSelect() },
        modifier = Modifier.heightIn(min = if (withIcon) Sizes.door else Sizes.touchTarget).semantics {
            role = Role.Tab
            selected = chosen
            contentDescription = spoken
        },
        shapes = when (index) {
            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
            LibraryKind.entries.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
        },
        colors = ToggleButtonDefaults.colors(
            containerColor = scheme.primaryContainer, contentColor = scheme.onPrimaryContainer,
            checkedContainerColor = scheme.primary, checkedContentColor = scheme.onPrimary,
        ),
        contentPadding = PaddingValues(horizontal = Spacing.xs, vertical = Spacing.xs),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            // Without its icon a kind is still marked: the dot follows the name.
            if (withIcon) Marked(dot) { Icon(kind.icon, contentDescription = null) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(stringResource(kind.label), style = LocusType.chip, maxLines = 1, softWrap = false)
                if (dot && !withIcon) Badge(containerColor = MaterialTheme.colorScheme.surface) { StatusDot(Tone.Caution) }
            }
        }
    }
}

/** [content] with the caution dot at its corner. */
@Composable
private fun Marked(dot: Boolean, content: @Composable () -> Unit) {
    BadgedBox(badge = { if (dot) Badge(containerColor = MaterialTheme.colorScheme.surface) { StatusDot(Tone.Caution) } }) { content() }
}

/** Pieces side by side, each at its natural width; the room left over in the line is shared equally. */
@Composable
private fun Filled(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val gap = Spacing.xxs.roundToPx()
        val natural = measurables.map { it.maxIntrinsicWidth(constraints.maxHeight) }
        val spare = ((constraints.minWidth - gap * (measurables.size - 1) - natural.sum()) / measurables.size.coerceAtLeast(1)).coerceAtLeast(0)
        val height = measurables.zip(natural).maxOf { (m, w) -> m.minIntrinsicHeight(w + spare) }
        val placed = measurables.zip(natural).map { (m, w) -> m.measure(Constraints(minWidth = w + spare, maxWidth = w + spare, minHeight = height, maxHeight = height)) }
        layout(placed.sumOf { it.width } + gap * (placed.size - 1), placed.maxOf { it.height }) {
            var x = 0
            placed.forEach { it.placeRelative(x, 0); x += it.width + gap }
        }
    }
}

/** From here on names stack instead of standing side by side, as the shared parts do. */
private const val LARGE_FONT = 1.5f
