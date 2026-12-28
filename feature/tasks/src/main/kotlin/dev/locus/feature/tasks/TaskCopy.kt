package dev.locus.feature.tasks

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.locus.core.model.ModeNote
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.ScheduledTask

/**
 * What a new task's draft keeps from the task it duplicates (docs/design/scheduled-runs.md, "Duplicate") beyond its
 * visible fields. [planNote]: a scheduled workflow's plan, which the sheet doesn't show; null for an ordinary task.
 * [tokenLeftOut]: that task has an ntfy access token, which is never copied, so the sheet says to enter one.
 */
data class TaskCopy(val planNote: String? = null, val tokenLeftOut: Boolean = false)

/**
 * A new task filled in from [task], named [title]: the same prompt, start, conditions and choices, and none of its
 * runs, results or events. [hasToken] only says that [task] has an access token; the copy starts without one.
 */
internal fun TaskDraft.Companion.duplicate(task: ScheduledTask, title: String, hasToken: Boolean, timeOfDay: Int?): TaskDraft =
    of(task, hasToken = false, timeOfDay = timeOfDay).copy(
        title = title,
        tokenTopic = "",
        copied = TaskCopy(WorkflowRender.split(task.prompt).second, tokenLeftOut = hasToken),
    )

/** The prompt a new task is created with: what the sheet shows, and the plan of the workflow it was copied from. */
internal val TaskDraft.promptToCreate: String
    get() = copied?.planNote?.let { prompt.trim() + ModeNote.wrap(it) } ?: prompt

/** The line atop a new task's sheet filled in from another task. */
@Composable
internal fun CopiedTaskNote() = SupportingText(stringResource(R.string.tasks_sheet_copied))
