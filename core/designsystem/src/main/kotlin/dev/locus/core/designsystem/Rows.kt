package dev.locus.core.designsystem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow

// Rows for a CardGroup of ListRows with a 36dp leading tile; dividers between them use Insets.iconRow.

/** A list row's trailing chevron: the row opens a page or a sheet. */
@Composable
fun RowChevron() {
    Icon(LocusIcons.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** The last row of a group: adds (or imports) an item. */
@Composable
fun AddRow(title: String, icon: ImageVector = LocusIcons.Add, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(icon, tint = MaterialTheme.colorScheme.primary)
        Text(title, Modifier.padding(start = Spacing.md), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
    }
}

/**
 * A row that opens in place to show [content] under it. Shows [badge] as a pill, or else [meta] as
 * small text, at the end; the subtitle shows more lines while open. [icon] sits on a neutral tile;
 * [iconDescription] is what TalkBack reads for it.
 */
@Composable
fun ExpandableRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    badge: String? = null,
    meta: String? = null,
    startExpanded: Boolean = false,
    badgeTone: Tone = Tone.Caution,
    /** When this changes the row returns to [startExpanded]; by default when the badge changes. */
    expandKey: String? = badge,
    iconDescription: String? = null,
    content: @Composable () -> Unit,
) = ExpandableRow(
    title = title,
    subtitle = subtitle,
    leading = { IconTile(icon, contentDescription = iconDescription) },
    badge = badge,
    meta = meta,
    startExpanded = startExpanded,
    badgeTone = badgeTone,
    expandKey = expandKey,
    content = content,
)

/**
 * [ExpandableRow] with its own [leading] tile (36dp, like [IconTile]): a logo or a monogram, such as
 * `ConnectorIcon` for a connector.
 */
@Composable
fun ExpandableRow(
    title: String,
    subtitle: String,
    leading: @Composable () -> Unit,
    badge: String? = null,
    meta: String? = null,
    startExpanded: Boolean = false,
    badgeTone: Tone = Tone.Caution,
    /** When this changes the row returns to [startExpanded]; by default when the badge changes. */
    expandKey: String? = badge,
    content: @Composable () -> Unit,
) {
    var expanded by rememberSaveable(title, expandKey) { mutableStateOf(startExpanded) }
    val large = isLargeFont()
    val turn by animateFloatAsState(if (expanded) CHEVRON_OPEN else 0f, label = "chevron")
    val toggleLabel = stringResource(if (expanded) R.string.common_collapse else R.string.common_expand)
    val state = stringResource(if (expanded) R.string.common_expanded else R.string.common_collapsed)
    Column(Modifier.fillMaxWidth()) {
        // Only the header toggles: the opened content keeps its own buttons and selectable text, and
        // TalkBack reads it apart from the header instead of as one long button.
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = toggleLabel) { expanded = !expanded }
                .semantics { stateDescription = state }
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leading()
            Column(Modifier.weight(1f).padding(horizontal = Spacing.md)) {
                Text(title, Modifier.rowTitle(), style = LocusType.rowTitle, maxLines = if (large) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (expanded) 6 else 1, overflow = TextOverflow.Ellipsis)
                if (large) {
                    when {
                        badge != null -> Box(Modifier.padding(top = Spacing.xs)) { StatusPill(badge, badgeTone) }
                        meta != null -> Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            when {
                // At a large font the badge or meta goes under the subtitle instead, so the text keeps the width.
                large -> Unit
                badge != null -> Box(Modifier.atMostShare(TRAILING_SHARE)) { StatusPill(badge, badgeTone) }
                meta != null -> Text(
                    meta,
                    Modifier.atMostShare(TRAILING_SHARE),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                )
            }
            Icon(
                LocusIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = Spacing.xs).size(IconSize.medium).rotate(turn),
            )
        }
        AnimatedVisibility(expanded) {
            // Under the title, past the tile: one text edge in the card. At a large font the content
            // takes the full width instead, so it isn't squeezed.
            val start = if (large) Spacing.lg else Insets.iconRow
            Column(
                Modifier.padding(start = start, end = Spacing.lg, bottom = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) { content() }
        }
    }
}

private const val CHEVRON_OPEN = 90f
