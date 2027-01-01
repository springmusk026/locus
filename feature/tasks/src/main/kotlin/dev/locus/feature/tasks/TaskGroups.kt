package dev.locus.feature.tasks

import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.data.tasks.ScheduledRun
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TriggerHealth

/**
 * The task list in the order the screen shows it (docs/design/scheduled-runs.md, "The list"): what needs the user, what
 * failed (the latest first), what runs, what comes next (the soonest first), what waits for an event, what is paused.
 * Every task is in exactly one of them.
 */
internal data class TaskGroups(
    /** On, but its source can't be read until the user allows or sets up something, or its model is gone and another has to be picked. */
    val needsYou: List<TaskItem> = emptyList(),
    /** On, and its last run or source check didn't work. */
    val failed: List<TaskItem> = emptyList(),
    /** Running or waiting to start, whatever it was before. */
    val running: List<TaskItem> = emptyList(),
    val comingUp: List<TaskItem> = emptyList(),
    val waiting: List<TaskItem> = emptyList(),
    val paused: List<TaskItem> = emptyList(),
) {
    /** Every task there is, is paused. */
    val allPaused: Boolean get() = paused.isNotEmpty() && listOf(needsYou, failed, running, comingUp, waiting).all { it.isEmpty() }

    /** Nothing in [running] has started yet. */
    val onlyQueued: Boolean get() = running.isNotEmpty() && running.all { it.active == RunNowStatus.QUEUED }

    companion object {
        fun of(tasks: List<TaskItem>): TaskGroups {
            val by = tasks.groupBy(::placeOf)
            fun at(place: Place) = by[place].orEmpty()
            return TaskGroups(
                needsYou = at(Place.NEEDS_YOU),
                failed = at(Place.FAILED).sortedByDescending { failedAt(it.task) ?: 0 },
                running = at(Place.RUNNING),
                comingUp = at(Place.COMING_UP).sortedBy { it.nextAt ?: Long.MAX_VALUE },
                waiting = at(Place.WAITING),
                paused = at(Place.PAUSED),
            )
        }

        private enum class Place { NEEDS_YOU, FAILED, RUNNING, COMING_UP, WAITING, PAUSED }

        private fun placeOf(item: TaskItem): Place = when {
            item.active != null -> Place.RUNNING
            !item.task.enabled -> Place.PAUSED
            needsSetUp(item.task) || item.needsModel -> Place.NEEDS_YOU
            hasFailed(item.task) -> Place.FAILED
            item.task.trigger != null -> Place.WAITING
            else -> Place.COMING_UP
        }
    }
}

/** Whether [task]'s source waits for the user: no access, or nothing set up to read. */
internal fun needsSetUp(task: ScheduledTask): Boolean =
    task.trigger != null && task.triggerHealth in setOf(TriggerHealth.NO_PERMISSION, TriggerHealth.NOT_SET_UP)

/** Whether [task]'s last source check failed, which says more than its last run: nothing starts it now. */
internal fun checkFailed(task: ScheduledTask): Boolean = task.trigger != null && task.triggerHealth == TriggerHealth.ERROR

/** Whether the last check or run didn't work. A run the user ended themselves (taken over, turned off) isn't a failure. */
internal fun hasFailed(task: ScheduledTask): Boolean = checkFailed(task) || (lastRunProblem(task) != null && !endedByUser(task))

internal fun endedByUser(task: ScheduledTask): Boolean =
    task.lastOutcome == TaskRunOutcome.STOPPED && task.lastSummary in setOf(ScheduledRun.TAKEN_OVER_SUMMARY, ScheduledRun.TURNED_OFF_SUMMARY)

/** When what [hasFailed] says happened. */
internal fun failedAt(task: ScheduledTask): Long? = if (checkFailed(task)) task.triggerCheckedAt else task.lastRunAt

/**
 * Why it failed, without the "Failed: " or "Stopped: " in front, which the label above says; null when nothing was
 * recorded. Core's English, as the chat has it.
 */
internal fun failureReason(task: ScheduledTask): String? {
    val text = (if (checkFailed(task)) task.triggerMessage else task.lastSummary)?.trim()?.removePrefix("Failed: ").orEmpty()
    // A stop is Locus's own sentence and goes on in small letters; a failure may start with a host's name, which stays as it is.
    val reason = if (text.startsWith(STOPPED)) text.removePrefix(STOPPED).replaceFirstChar(Char::uppercaseChar) else text
    return reason.ifEmpty { null }
}

/**
 * Whether running [task] again can help, so "Run again" is the main button on it and not "Open the run". It can't when the
 * stored reason names something to change first: a page in Settings, the account's billing or quota, another model, or a
 * request the provider refused (a 4xx other than "timed out", "conflict" and "too many"). Anything else may be over by now.
 */
internal fun newTryCanHelp(task: ScheduledTask): Boolean {
    val reason = task.lastSummary.orEmpty()
    return when {
        task.lastOutcome != TaskRunOutcome.FAILED -> true
        // Locus's own messages say it as a sentence of its own when a new try is worth it ("Try again, or pick another model.").
        "Try again" in reason && "Settings →" !in reason -> true
        else -> CHANGE_FIRST.none { reason.contains(it, ignoreCase = true) } && HTTP_STATUS.findAll(reason).none { it.groupValues[1].toInt() in REFUSALS }
    }
}

/** Parts of the messages (core/llm `LlmErrorText`) that name something to change before a new try. */
private val CHANGE_FIRST = listOf(
    "Settings →", "another model", "smaller model", "billing or spend limit", "out of credit", "daily quota", "usage limit",
    "ChatGPT plan use needs", "plan doesn't support", "doesn't allow this request type", "ChatGPT refused the request",
    "switched off", "switch off", "data retention", "data sharing", "declined",
)

private const val STOPPED = "Stopped: "
private val HTTP_STATUS = Regex("""HTTP (\d{3})""")
private val REFUSALS = (400..499).toSet() - setOf(408, 409, 429)
