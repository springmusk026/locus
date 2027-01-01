package dev.locus.feature.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.onContainer
import dev.locus.core.model.ScheduledTask

/**
 * An opened task: its prompt, schedule, conditions, last result and every action, without what its [surface] says and the
 * buttons it has ([offered]).
 */
@Composable
internal fun TaskDetails(row: TaskRowState, modifier: Modifier = Modifier, surface: TaskSays = TaskSays.NOTHING, offered: Set<TaskButton> = emptySet()) {
    val task = row.task
    val delivery = row.item.delivery
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text(WorkflowRender.visible(task.prompt), Modifier.fillMaxWidth(), style = LocusType.rowSupporting.copy(textDirection = TextDirection.Content))
        row.item.retirement?.takeIf { TaskButton.MODEL !in offered }?.let { TaskRetirementWarning(it, onSwitch = { row.list.onSwitchModel(task) }) }
        // The row says when it runs next, or that it runs: its schedule and how the last run went stand here.
        if (surface == TaskSays.NOTHING && (row.item.active != null || row.item.saysNextRun)) SupportingText(row.item.statusLine(row.list.clock))
        StartsWith(row, surface)
        SupportingText(conditionsText(LocalResources.current, task.conditions))
        if (surface != TaskSays.LAST_RUN) LastResult(task)
        delivery?.let { DeliveryBlock(it, it.nextAttemptAt?.let { at -> retryText(at, row) }, row.actions.onRetryDelivery) }
        DetailActions(row, offered)
    }
}

/** What starts it, beyond the schedule its row says: its events and what's wrong with their source, or that it has no set time. */
@Composable
private fun StartsWith(row: TaskRowState, surface: TaskSays) {
    val task = row.task
    val trigger = task.trigger
    if (trigger != null) {
        SupportingText(triggerDetails(trigger))
        when {
            surface == TaskSays.SOURCE || !task.enabled -> Unit
            // On red: a line of its own, not a card in a card. The surface names the source and says that it's offline.
            surface == TaskSays.LAST_RUN -> task.triggerMessage?.let { SupportingText(it) }
            else -> SourceProblem(task, row.calendar.denied, row.calendar.request)
        }
    } else if (row.item.timeOfDay == null && runsOnDays(task.intervalMinutes)) {
        // A daily task saved before tasks ran at a time of day: it drifts with each run until it's given one.
        SupportingText(stringResource(R.string.tasks_row_no_time))
    }
}

@Composable
private fun LastResult(task: ScheduledTask) {
    val summary = task.lastSummary?.trim()?.takeIf { it.isNotEmpty() } ?: return
    val problem = lastRunProblem(task)
    Column(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill), MaterialTheme.shapes.medium)
            .padding(Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Text(
            problem?.asString() ?: stringResource(if (task.lastNoNews) R.string.tasks_row_no_news else R.string.tasks_row_last_result),
            style = LocusType.chip,
            color = if (problem != null) Tone.Critical.onContainer() else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            summary, Modifier.fillMaxWidth(),
            style = LocusType.rowSupporting.copy(textDirection = TextDirection.Content), maxLines = 8, overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailActions(row: TaskRowState, offered: Set<TaskButton>) {
    val task = row.task
    val actions = row.actions
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.xs, Alignment.End)) {
        task.lastConversationId?.takeIf { TaskButton.OPEN_RUN !in offered }?.let { chat -> RowAction(stringResource(R.string.tasks_row_action_open_last_run), LocusIcons.Chats) { actions.onOpenChat(chat) } }
        if (task.trigger != null) {
            if (TaskButton.HISTORY !in offered) RowAction(stringResource(R.string.tasks_row_action_history), LocusIcons.Activity, onClick = actions.onHistory)
            RowAction(stringResource(R.string.tasks_row_action_test_event), LocusIcons.Send, onClick = actions.onTest)
        }
        val running = row.item.running
        if (TaskButton.RUN !in offered) RowAction(stringResource(if (running) R.string.tasks_row_action_running else R.string.tasks_row_action_run_now), LocusIcons.Play, enabled = !running, onClick = actions.onRunNow)
        if (TaskButton.EDIT !in offered) RowAction(stringResource(R.string.tasks_row_action_edit), LocusIcons.Edit, onClick = actions.onEdit)
        RowAction(stringResource(R.string.tasks_row_action_duplicate), LocusIcons.Copy, onClick = actions.onDuplicate)
        RowAction(stringResource(R.string.tasks_row_action_delete), LocusIcons.Trash, color = Tone.Critical.onContainer(), onClick = actions.onDelete)
    }
}

/** A text action under an opened task, with its icon (described by the label beside it). */
@Composable
internal fun RowAction(
    label: String,
    icon: ImageVector,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.primary,
    onClick: () -> Unit,
) {
    val colors = ButtonDefaults.textButtonColors(contentColor = color, disabledContentColor = color.copy(alpha = Emphasis.disabled))
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = Sizes.touchTarget), colors = colors) {
        Icon(icon, contentDescription = null, modifier = Modifier.padding(end = Spacing.xs).size(IconSize.small))
        Text(label, style = LocusType.label)
    }
}
