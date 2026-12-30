package dev.locus.feature.activity

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.Accent
import dev.locus.core.designsystem.ChipRow
import dev.locus.core.designsystem.ChipVariant
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SearchField
import dev.locus.core.designsystem.Spacing

/** Finding something: the search, one line of filters with the outcomes first, and how far back. */
@Composable
internal fun FilterBar(filters: ActivityFilters, inChat: Boolean, actions: FilterActions) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        SearchField(
            filters.query,
            actions.query,
            stringResource(if (inChat) R.string.activity_filters_search_chat else R.string.activity_filters_search_all),
        )
        val task = filters.task
        if (task != null) {
            // From a task receipt: that task's entries only. Tapping the chip shows the whole chat again.
            ChipRow { LineFilter(stringResource(R.string.activity_filters_task, task.label), icon = null, selected = true, onClick = actions.clearTask) }
            return@Column
        }
        ChipRow {
            StatusFilter.entries.forEach { s -> LineFilter(stringResource(s.label), s.icon(), filters.status == s) { actions.status(s.takeIf { filters.status != s }) } }
            KindFilter.entries.forEach { k -> LineFilter(stringResource(k.label), accentIcon(k.accent), filters.kind == k) { actions.kind(k.takeIf { filters.kind != k }) } }
        }
        ChoiceRow(
            stringResource(R.string.activity_filters_range),
            TimeRange.entries.map { stringResource(it.label) },
            selected = filters.range.ordinal,
            onSelect = { actions.range(TimeRange.entries[it]) },
        )
    }
}

/** A filter in the line. The one in use scrolls into view, so a list that's filtered always shows why. */
@Composable
private fun LineFilter(label: String, icon: ImageVector?, selected: Boolean, onClick: () -> Unit) {
    val place = remember { BringIntoViewRequester() }
    LaunchedEffect(selected) { if (selected) place.bringIntoView() }
    LocusChip(
        label,
        Modifier.bringIntoViewRequester(place),
        variant = ChipVariant.Filter,
        // The check takes the icon's place.
        icon = icon.takeIf { !selected },
        selected = selected,
        onClick = onClick,
    )
}

/** Nothing for these filters: which ones, and the way back to everything. */
@Composable
internal fun NoResults(filters: ActivityFilters, onClear: () -> Unit) {
    val picked = listOfNotNull(filters.status?.label, filters.kind?.label).map { stringResource(it) }.joinToString(" · ")
    EmptyState(
        when {
            filters.query.isNotBlank() || filters.task != null -> stringResource(R.string.activity_no_results_filtered_title)
            picked.isEmpty() -> stringResource(R.string.activity_no_results_period_title)
            else -> stringResource(R.string.activity_no_results_under, picked)
        },
        stringResource(R.string.activity_no_results_message),
        // Inside the list, under the filters: as tall as its content, with room around it, not the whole screen.
        Modifier.padding(vertical = Spacing.xxl),
        icon = LocusIcons.Search,
    ) { TextButton(onClick = onClear) { Text(stringResource(R.string.activity_no_results_clear)) } }
}

private fun StatusFilter.icon(): ImageVector = when (this) {
    StatusFilter.Failed -> LocusIcons.Error
    StatusFilter.Approved -> LocusIcons.Check
    StatusFilter.Declined -> LocusIcons.Close
    StatusFilter.Blocked -> LocusIcons.Lock
    StatusFilter.Reviewer -> LocusIcons.Shield
}

internal fun accentIcon(a: Accent) = when (a) {
    Accent.Files -> LocusIcons.File
    Accent.Web -> LocusIcons.Globe
    Accent.Linux -> LocusIcons.Terminal
    Accent.Memory -> LocusIcons.Library
    Accent.Device -> LocusIcons.Phone
    Accent.Connector -> LocusIcons.Plug
    Accent.Agent -> LocusIcons.Sparkle
}
