package dev.locus.feature.tasks

import androidx.annotation.StringRes
import dev.locus.core.data.tasks.WaitingFollowUp
import dev.locus.core.model.Reminder

/** A heading and the tasks under it. */
internal class TaskSection(@param:StringRes val title: Int, val items: List<TaskItem>)

internal val TaskGroups.runningSection get() = TaskSection(if (onlyQueued) R.string.tasks_section_queued else R.string.tasks_section_running, running)

internal val TaskGroups.laterSections
    get() = listOf(
        TaskSection(R.string.tasks_section_coming_up, comingUp),
        TaskSection(R.string.tasks_section_waiting, waiting),
        TaskSection(if (allPaused) R.string.tasks_list_status_paused else R.string.tasks_section_paused, paused),
    )

/** The keys of [taskSections]' items from the top, for the list to hold still by while tasks change groups (`rememberSteadyListState`). */
internal fun taskKeys(groups: TaskGroups, reminders: List<Reminder>, followUps: List<WaitingFollowUp> = emptyList()): List<String> {
    fun keys(section: TaskSection) = if (section.items.isEmpty()) emptyList() else listOf(headingKey(section.title)) + section.items.map { it.task.id }
    return (groups.needsYou + groups.failed).map { it.task.id } + keys(groups.runningSection) + followUpKeys(followUps) + reminderKeys(reminders) + groups.laterSections.flatMap(::keys)
}

internal fun headingKey(@StringRes title: Int) = "heading-$title"
