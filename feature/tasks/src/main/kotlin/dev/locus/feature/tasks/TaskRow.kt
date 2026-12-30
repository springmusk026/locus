package dev.locus.feature.tasks

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.data.widget.WidgetText
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.InlineSwitch
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.onContainer
import dev.locus.core.designsystem.relativeTimeInSentence
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TriggerHealth

/** What the list asks the screen and its view model to do with a task. */
internal class TaskListActions(
    val clock: () -> RunClock,
    val onOpenChat: (String) -> Unit,
    val onHistory: (ScheduledTask) -> Unit,
    val onTest: (ScheduledTask) -> Unit,
    val onRunNow: (ScheduledTask) -> Unit,
    val onCheckNow: (ScheduledTask) -> Unit,
    val onEdit: (ScheduledTask) -> Unit,
    val onDuplicate: (ScheduledTask) -> Unit,
    val onDelete: (ScheduledTask) -> Unit,
    val onRetryDelivery: (ScheduledTask) -> Unit,
    val onEnabled: (ScheduledTask, Boolean) -> Unit,
    val onSwitchModel: (ScheduledTask) -> Unit,
    /** Asks for calendar access, then checks the task's calendar. */
    val calendarAccess: @Composable (ScheduledTask) -> CalendarAccess,
)

/** One task on screen, whichever surface it is in: open or not, and what its buttons do. */
internal class TaskRowState(
    val item: TaskItem,
    val open: Boolean,
    val onToggle: () -> Unit,
    val actions: TaskRowActions,
    val list: TaskListActions,
    val calendar: CalendarAccess,
) {
    val task: ScheduledTask get() = item.task
}

@Composable
internal fun rememberTaskRow(item: TaskItem, list: TaskListActions): TaskRowState {
    val task = item.task
    var open by rememberSaveable(task.id) { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    SheetWhen(confirmDelete) {
        ConfirmSheet(
            title = stringResource(R.string.tasks_row_delete_title, task.title),
            message = stringResource(if (task.trigger != null) R.string.tasks_row_delete_message_event else R.string.tasks_row_delete_message_schedule),
            confirmLabel = stringResource(R.string.tasks_row_delete_confirm),
            tone = Tone.Critical,
            onConfirm = { list.onDelete(task); confirmDelete = false },
            onDismiss = { confirmDelete = false },
        )
    }
    val actions = TaskRowActions(
        onOpenChat = list.onOpenChat, onHistory = { list.onHistory(task) }, onTest = { list.onTest(task) }, onRunNow = { list.onRunNow(task) },
        onEdit = { list.onEdit(task) }, onDuplicate = { list.onDuplicate(task) }, onDelete = { confirmDelete = true }, onRetryDelivery = { list.onRetryDelivery(task) },
    )
    return TaskRowState(item, open, { open = !open }, actions, list, list.calendarAccess(task))
}

/** What TalkBack adds to a task's row or header: whether it's open, and the actions that otherwise wait inside it. */
@Composable
internal fun Modifier.taskSemantics(row: TaskRowState): Modifier {
    val actions = taskRowCustomActions(row.item, row.actions)
    val state = stringResource(if (row.open) dev.locus.core.designsystem.R.string.common_expanded else dev.locus.core.designsystem.R.string.common_collapsed)
    return semantics { customActions = actions; stateDescription = state }
}

@Composable
internal fun TaskSwitch(row: TaskRowState) = InlineSwitch(
    checked = row.task.enabled,
    onCheckedChange = { row.list.onEnabled(row.task, it) },
    contentDescription = stringResource(if (row.task.trigger != null) R.string.tasks_row_switch_event else R.string.tasks_row_switch_schedule, row.task.title),
)

/** A task that needs nothing: its name, when it runs next (or what it waits for) and what it last found; all of it when opened. */
@Composable
internal fun TaskListRow(row: TaskRowState) = Column(Modifier.fillMaxWidth()) {
    val source = row.task.trigger?.source
    ListRow(
        title = row.task.title,
        modifier = Modifier.taskSemantics(row),
        onClick = row.onToggle,
        leading = source?.let { { ShapedIcon(it.icon()) } },
        titleMaxLines = 3,
        strong = true,
        meta = {
            TaskWhen(row)
            // Opened, the whole result and its delivery stand below.
            if (!row.open) LastFound(row)
            row.item.retirement?.let { TaskRetirementLabel(it) }
        },
        trailing = { TaskSwitch(row) },
    )
    AnimatedVisibility(row.open) { TaskDetails(row, Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.sm)) }
}

/** The first line under the name: a run going, else when the next one is due, what the task waits for, or its schedule while it's off. */
@Composable
private fun TaskWhen(row: TaskRowState) {
    val item = row.item
    val run = item.active
    if (run != null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            InlineSpinner(Modifier.padding(end = Spacing.xs), size = IconSize.small, color = MaterialTheme.colorScheme.primary)
            Text(runNowLine(run, item.forEvent).asString(), style = LocusType.rowSupporting, color = MaterialTheme.colorScheme.primary)
        }
        return
    }
    val offline = item.task.enabled && item.task.triggerHealth == TriggerHealth.OFFLINE && item.task.trigger != null
    val text = when {
        !item.task.enabled -> item.scheduleLine()
        item.saysNextRun && item.nextAt != null -> nextRunLine(LocalResources.current, item.nextAt, item.timeOfDay != null, row.list.clock())
        else -> item.statusLine()
    }
    Text(
        text,
        style = LocusType.rowSupporting,
        color = if (offline) Tone.Caution.onContainer() else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The second line: what the last run found, in its first words, or that its result hasn't been delivered. */
@Composable
private fun LastFound(row: TaskRowState) {
    val delivery = row.item.delivery
    val retryAt = delivery?.nextAttemptAt?.let { retryText(it, row) }
    val undelivered = delivery?.let { deliveryLine(it, retryAt) }
    if (delivery != null && undelivered != null) {
        DeliveryMetaLine(delivery, undelivered)
        return
    }
    val found = if (row.task.lastNoNews) stringResource(R.string.tasks_row_no_news) else row.task.lastSummary?.let { WidgetText.clean(it, { text -> text }, FOUND_MAX) }
    if (!found.isNullOrEmpty()) SupportingText(found, style = LocusType.rowSupporting.directedBy(found), maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun retryText(at: Long, row: TaskRowState): String = row.list.clock().let { retryTimeText(LocalContext.current, at, it.now, it.zone) }

/** "Daily at 7:00 AM · ran 2 hours ago" ([taskStatusLine]). */
@Composable
internal fun TaskItem.statusLine(): String {
    val context = LocalContext.current
    val resources = LocalResources.current
    return taskStatusLine(task, timeOfDay?.let { clockText(context, it) }) { relativeTimeInSentence(resources, it) }.asString()
}

/** "Daily at 7:00 AM", or what an event task waits for ("Calendar"). */
@Composable
internal fun TaskItem.scheduleLine(): String {
    val context = LocalContext.current
    return scheduleWords(task, timeOfDay?.let { clockText(context, it) }).asString()
}

/** A button an opened task has that the surface it's on may show already. */
internal enum class TaskButton { OPEN_RUN, HISTORY, RUN }

/** Whether its row says when it runs next, not what it waits for or how the last run went. */
internal val TaskItem.saysNextRun: Boolean get() = task.enabled && task.trigger == null && nextAt != null

/** More than two lines hold at any width. */
private const val FOUND_MAX = 240
