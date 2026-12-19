package dev.locus.feature.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RadioRow
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.TaskNotify

/**
 * "Notify" on the task sheet: after every run, only when a run has news, or only for proposals and failures
 * (docs/design/scheduled-runs.md, "Notify"). Proposals, approvals and failures notify in every mode.
 */
@Composable
internal fun NotifyChoice(notify: TaskNotify, onChange: (TaskNotify) -> Unit, modifier: Modifier = Modifier) {
    // The sheet's own spacing between its rows, so it sits as if laid out in the sheet directly.
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        Text(stringResource(R.string.tasks_sheet_notify), style = LocusType.cardTitle)
        CardGroup {
            CHOICES.forEachIndexed { i, (mode, title, note) ->
                if (i > 0) GroupDivider()
                RadioRow(stringResource(title), notify == mode, onSelect = { onChange(mode) }, subtitle = stringResource(note), subtitleMaxLines = 3, titleMaxLines = 3)
            }
        }
        SupportingText(stringResource(R.string.tasks_sheet_notify_note))
    }
}

/** The modes in the order the sheet lists them, with their title and one-line note. */
private val CHOICES = listOf(
    Triple(TaskNotify.ALWAYS, R.string.tasks_sheet_notify_always, R.string.tasks_sheet_notify_always_note),
    Triple(TaskNotify.NEWS, R.string.tasks_sheet_notify_news, R.string.tasks_sheet_notify_news_note),
    Triple(TaskNotify.PROBLEMS, R.string.tasks_sheet_notify_problems, R.string.tasks_sheet_notify_problems_note),
)
