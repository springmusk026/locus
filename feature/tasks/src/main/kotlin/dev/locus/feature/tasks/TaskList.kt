package dev.locus.feature.tasks

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.BottomDock
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.joinedItems
import dev.locus.core.model.SettingsDestination

/** The tasks: first what needs the user and what failed, each one surface in its state's colour, then the rest by what happens next. */
internal fun LazyListScope.taskSections(groups: TaskGroups, list: TaskListActions, reminders: LazyListScope.() -> Unit) {
    itemsIndexed(groups.needsYou, key = { _, item -> item.task.id }) { i, item -> NeedsYouTask(rememberTaskRow(item, list), i, groups.needsYou.size, Modifier.animateItem()) }
    itemsIndexed(groups.failed, key = { _, item -> item.task.id }) { i, item ->
        val apart = if (i == 0 && groups.needsYou.isNotEmpty()) Modifier.padding(top = Spacing.md) else Modifier
        FailedTask(rememberTaskRow(item, list), i, groups.failed.size, Modifier.animateItem().then(apart))
    }
    section(if (groups.onlyQueued) R.string.tasks_section_queued else R.string.tasks_section_running, groups.running, list)
    reminders()
    section(R.string.tasks_section_coming_up, groups.comingUp, list)
    section(R.string.tasks_section_waiting, groups.waiting, list)
    section(if (groups.allPaused) R.string.tasks_list_status_paused else R.string.tasks_section_paused, groups.paused, list)
}

private fun LazyListScope.section(@StringRes title: Int, items: List<TaskItem>, list: TaskListActions) {
    if (items.isEmpty()) return
    heading(title)
    joinedItems(items, key = { it.task.id }) { TaskListRow(rememberTaskRow(it, list)) }
}

internal fun LazyListScope.heading(@StringRes title: Int) = item(key = "heading-$title") { SectionLabel(stringResource(title), Modifier.animateItem(), large = true) }

/** Tasks to start from, each a tap away from a filled-in sheet. */
internal fun LazyListScope.ideas(onMorningDigest: () -> Unit, onNewsDigest: () -> Unit) {
    heading(R.string.tasks_section_ideas)
    item(key = "ideas") {
        Column(Modifier.animateItem()) {
            Idea(0, stringResource(R.string.tasks_list_morning_title), stringResource(R.string.tasks_list_morning_subtitle), onMorningDigest)
            Idea(1, stringResource(R.string.tasks_list_news_title), stringResource(R.string.tasks_list_news_subtitle), onNewsDigest)
        }
    }
}

@Composable
private fun Idea(index: Int, title: String, subtitle: String, onClick: () -> Unit) =
    JoinedPiece(index, 2, color = MaterialTheme.colorScheme.secondaryContainer) {
        ListRow(
            title,
            subtitle = subtitle,
            subtitleMaxLines = 3,
            leading = { Icon(if (index == 0) LocusIcons.Sunrise else LocusIcons.Note, contentDescription = null) },
            trailing = { Icon(LocusIcons.Add, contentDescription = null) },
            onClick = onClick,
        )
    }

/** How many are on, and what every task has in common: read-only, on a network, when Android and the battery allow. */
internal fun LazyListScope.listNotes(tasks: List<TaskItem>) = item(key = "notes") {
    Column(Modifier.animateItem().fillMaxWidth().padding(top = Spacing.xl)) {
        if (tasks.isNotEmpty()) SupportingText(stringResource(R.string.tasks_list_status_on, tasks.count { it.task.enabled }, tasks.size), Modifier.padding(bottom = Spacing.xs))
        SettingsLink(SettingsDestination.Battery, hint = stringResource(R.string.tasks_list_battery_hint))
    }
}

/** No tasks and no reminders yet: what a task is, and the button to make one. The ideas follow. */
@Composable
internal fun NoTasks(onNew: () -> Unit) = StateSurface(Tone.Neutral) {
    StateHeader(stringResource(R.string.tasks_list_empty_title), Tone.Neutral, icon = LocusIcons.Clock)
    SupportingText(stringResource(R.string.tasks_list_empty_message), Modifier.padding(top = Spacing.lg), style = LocusType.rowSupporting)
    MainButton(stringResource(R.string.tasks_list_new), onNew, Modifier.fillMaxWidth().padding(top = Spacing.xl), icon = LocusIcons.Add)
}

/** The tasks couldn't be read. */
@Composable
internal fun TasksError(message: String, onRetry: () -> Unit) = StateSurface(Tone.Critical) {
    StateHeader(stringResource(R.string.tasks_list_error_title), Tone.Critical, icon = LocusIcons.Alert)
    SupportingText(message, Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting)
    MainButton(stringResource(dev.locus.core.designsystem.R.string.common_try_again), onRetry, Modifier.fillMaxWidth().padding(top = Spacing.xl))
}

/** New task, always at hand under the list. */
@Composable
internal fun NewTaskDock(onNew: () -> Unit) = BottomDock { NewTaskButton(onNew, Modifier.padding(horizontal = Spacing.lg).padding(bottom = Spacing.md)) }

@Composable
internal fun NewTaskButton(onNew: () -> Unit, modifier: Modifier = Modifier) =
    MainButton(stringResource(R.string.tasks_list_new), onNew, modifier.fillMaxWidth(), icon = LocusIcons.Add, tonal = true)
