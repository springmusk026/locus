package dev.locus.feature.tasks

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.SettingsLinkIn
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.hasSettingsAction
import dev.locus.core.designsystem.relativeTimeInSentence
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TriggerHealth

/**
 * A task whose last run or source check failed, on red: when, why, when it's tried again, and the two things to do about it.
 * Several are one surface: the latest first with all of it, the others under it with when and why until they're opened, so
 * a night offline that failed every task doesn't fill the screen with buttons.
 */
@Composable
internal fun FailedTask(row: TaskRowState, index: Int, count: Int, modifier: Modifier = Modifier) {
    val whole = index == 0 || row.open
    val clock = row.list.clock
    // A source that can't be reached is no failure, but the next event waits for it.
    val offline = row.task.trigger != null && row.task.triggerHealth == TriggerHealth.OFFLINE
    TaskSurface(
        row, Tone.Critical, failedLabel(row.task, clock), LocusIcons.Alert.takeIf { index == 0 }, index, count,
        says = if (checkFailed(row.task)) TaskSays.SOURCE else TaskSays.LAST_RUN, modifier = modifier, offered = offeredFor(row.task),
        about = {
            failureReason(row.task)?.let { Reason(it, whole = row.open) }
            if (whole) {
                SupportingText(
                    scheduleAndNext(LocalResources.current, if (offline) row.item.statusLine(clock) else row.item.scheduleLine(), row.item.nextAt, row.item.timeOfDay != null, clock),
                    Modifier.padding(top = Spacing.xs), style = LocusType.rowSupporting,
                )
            }
        },
    ) {
        if (whole) {
            SettingsLinkIn(failureReason(row.task), Modifier.padding(top = Spacing.sm))
            FailedButtons(row, Modifier.padding(top = Spacing.lg))
        }
    }
}

/** What [FailedButtons] has, so the opened details don't offer it twice. */
private fun offeredFor(task: ScheduledTask): Set<TaskButton> = if (checkFailed(task)) setOf(TaskButton.HISTORY) else setOf(TaskButton.OPEN_RUN, TaskButton.RUN)

/** A task that can't notice its events until the user allows or sets up its source, on amber, with the button that does. */
@Composable
internal fun NeedsYouTask(row: TaskRowState, index: Int, count: Int, modifier: Modifier = Modifier) = TaskSurface(
    row, Tone.Caution, row.item.statusLine(row.list.clock), row.task.trigger?.source?.icon().takeIf { index == 0 }, index, count, TaskSays.SOURCE, modifier = modifier,
    offered = if (setInTheTask(row.task)) setOf(TaskButton.EDIT) else emptySet(),
    about = {
        val message = row.task.triggerMessage
        if (message != null) Reason(if (asksInSettings(row)) stringResource(R.string.tasks_trigger_calendar_denied, message) else message, whole = true)
    },
) {
    val context = LocalContext.current
    val wide = Modifier.fillMaxWidth().padding(top = Spacing.lg)
    when {
        setInTheTask(row.task) -> MainButton(stringResource(R.string.tasks_row_action_edit), { row.list.onEdit(row.task) }, wide)
        row.task.triggerHealth != TriggerHealth.NO_PERMISSION -> SettingsLinkIn(row.task.triggerMessage, Modifier.padding(top = Spacing.sm))
        row.calendar.denied -> MainButton(stringResource(R.string.tasks_trigger_open_app_settings), { context.startActivity(appSettingsIntent(context.packageName)) }, wide)
        else -> MainButton(stringResource(R.string.tasks_trigger_allow_calendar), row.calendar.request, wide)
    }
}

/** What its source lacks is set in the task itself (a topic, its token): its message names no page of the settings. */
private fun setInTheTask(task: ScheduledTask) = task.triggerHealth != TriggerHealth.NO_PERMISSION && !hasSettingsAction(task.triggerMessage)

private fun asksInSettings(row: TaskRowState) = row.task.triggerHealth == TriggerHealth.NO_PERMISSION && row.calendar.denied

/** What the two have in common: the header and what it's [about] open the task's details, under [todo]. */
@Composable
internal fun TaskSurface(
    row: TaskRowState,
    tone: Tone,
    label: String,
    icon: ImageVector?,
    index: Int,
    count: Int,
    says: TaskSays,
    about: @Composable ColumnScope.() -> Unit,
    modifier: Modifier = Modifier,
    offered: Set<TaskButton> = emptySet(),
    todo: @Composable ColumnScope.() -> Unit,
) = StateSurface(tone, modifier, index, count) {
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).taskSemantics(row).clickable(onClick = row.onToggle)) {
        StateHeader(row.task.title, tone, label = label, icon = icon, trailing = { TaskSwitch(row) })
        about()
    }
    row.item.retirement?.let { TaskRetirementLabel(it, Modifier.padding(top = Spacing.sm)) }
    todo()
    AnimatedVisibility(row.open) { TaskDetails(row, Modifier.padding(top = Spacing.lg), surface = says, offered = offered) }
}

@Composable
internal fun Reason(text: String, whole: Boolean) = Text(
    text, Modifier.padding(top = Spacing.md), style = LocusType.body.directedBy(text), maxLines = if (whole) Int.MAX_VALUE else REASON_LINES, overflow = TextOverflow.Ellipsis,
)

/** "Failed 20 minutes ago", "Stopped yesterday", "Check failed 5 minutes ago". */
@Composable
private fun failedLabel(task: ScheduledTask, clock: RunClock): String {
    val at = failedAt(task)?.let { relativeTimeInSentence(it, clock.now) }
    val (with, without) = when {
        checkFailed(task) -> R.string.tasks_failed_check_at to R.string.tasks_failed_check
        task.lastOutcome == TaskRunOutcome.STOPPED -> R.string.tasks_failed_stopped_at to R.string.tasks_failed_stopped
        else -> R.string.tasks_failed_at to R.string.tasks_failed
    }
    return if (at != null) stringResource(with, at) else stringResource(without)
}

/** "Open the run" and "Run again", the main one being what can help ([newTryCanHelp]). A failed check offers its history and another check. */
@Composable
private fun FailedButtons(row: TaskRowState, modifier: Modifier = Modifier) {
    val task = row.task
    val look = when {
        checkFailed(task) -> ButtonSpec(stringResource(R.string.tasks_row_action_history), row.actions.onHistory)
        else -> task.lastConversationId?.let { chat -> ButtonSpec(stringResource(R.string.tasks_failed_open_run), { row.actions.onOpenChat(chat) }) }
    }
    val again = if (checkFailed(task)) ButtonSpec(stringResource(R.string.tasks_failed_check_again), { row.list.onCheckNow(task) })
    else ButtonSpec(stringResource(R.string.tasks_failed_run_again), row.actions.onRunNow)
    when {
        look == null -> MainButton(again.label, again.onClick, modifier.fillMaxWidth())
        checkFailed(task) || row.item.lostModel?.changed == true || newTryCanHelp(task) -> JoinedButtons(quiet = look, main = again, modifier)
        else -> JoinedButtons(quiet = again, main = look, modifier)
    }
}

/** A closed task shows this much of a long reason. */
private const val REASON_LINES = 3
