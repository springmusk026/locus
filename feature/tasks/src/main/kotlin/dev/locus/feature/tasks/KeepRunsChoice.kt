package dev.locus.feature.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.tasks.KeepRuns
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Segmented
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText

/**
 * "Keep task run chats" on the task sheet: the last 10, 50 or 200 of its run chats, or all, and what that keeps
 * (docs/design/scheduled-runs.md, "Run chats"). The same header, segmented choice and supporting line as "How often".
 */
@Composable
internal fun KeepRunsChoice(keepRuns: Int, onChange: (Int) -> Unit, modifier: Modifier = Modifier) {
    // A value the sheet doesn't offer (written by a newer version, say) shows as the default until another is picked.
    val shown = KeepRuns.offered(keepRuns)
    // The sheet's own spacing between its rows, so it sits as if laid out in the sheet directly.
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        Text(stringResource(R.string.tasks_sheet_keep_runs), style = LocusType.cardTitle)
        Segmented(
            KeepRuns.CHOICES.map { if (it == KeepRuns.ALL) stringResource(R.string.tasks_sheet_keep_runs_all) else stringResource(R.string.tasks_sheet_keep_runs_last, it) },
            selected = KeepRuns.CHOICES.indexOf(shown),
            onSelect = { onChange(KeepRuns.CHOICES[it]) },
            modifier = Modifier.fillMaxWidth(),
            compact = true,
        )
        SupportingText(
            if (shown == KeepRuns.ALL) {
                stringResource(R.string.tasks_sheet_keep_runs_note_all)
            } else {
                pluralStringResource(R.plurals.tasks_sheet_keep_runs_note, shown, shown)
            },
        )
    }
}
