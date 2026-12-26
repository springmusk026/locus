package dev.locus.feature.chat

import dev.locus.core.designsystem.directedBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.locus.core.data.tasks.TaskDraftLinks
import dev.locus.core.data.tasks.TaskDraftMark
import dev.locus.core.data.tasks.TaskOrigin
import dev.locus.core.data.tasks.TaskPrefill
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.ChatSizes
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusPill
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.onContainer
import dev.locus.core.designsystem.scheduleText
import dev.locus.core.model.ProviderDrafts
import dev.locus.core.model.TaskProposal

/** Where a task_draft card stands: waiting for review, dismissed, or saved as a task. */
internal enum class TaskDraftState {
    Waiting,
    Dismissed,
    Saved,

    /** Saved, and the task has since been deleted from Tasks. */
    Removed,
    ;

    companion object {
        /**
         * The state [mark] means. [taskIds] are the tasks that exist, null while that isn't known: a saved draft
         * reads as [Removed] only when the list is known and its task isn't in it.
         */
        fun of(mark: TaskDraftMark?, taskIds: Set<String>? = null): TaskDraftState = when (mark) {
            null -> Waiting
            TaskDraftMark.Dismissed -> Dismissed
            is TaskDraftMark.Saved -> if (taskIds != null && mark.taskId !in taskIds) Removed else Saved
        }
    }
}

/**
 * What this chat can do with tasks (docs/design/scheduled-runs.md, "From a chat"): its task_draft cards' marks,
 * Review and Dismiss on a card, Open Tasks, and "Repeat as a task" on a message. Empty in previews and where
 * Tasks can't be opened, so nothing is offered that would go nowhere.
 */
@Immutable
internal class TaskDraftActions(
    val marks: Map<String, TaskDraftMark> = emptyMap(),
    /** The tasks that exist, once known ([TaskDraftState.of]). */
    val taskIds: Set<String>? = null,
    val review: ((ChatItem.TaskDraft) -> Unit)? = null,
    val dismiss: (ChatItem.TaskDraft) -> Unit = {},
    val openTasks: (() -> Unit)? = null,
    /** "Repeat as a task" on a user message, with its text. */
    val repeat: ((String) -> Unit)? = null,
) {
    fun stateOf(item: ChatItem.TaskDraft): TaskDraftState = TaskDraftState.of(marks[item.callId], taskIds)
}

internal val LocalTaskDrafts = compositionLocalOf { TaskDraftActions() }

/**
 * [TaskDraftActions] for [conversationId]: Review and Repeat leave the task's fields for Tasks ([TaskDraftLinks],
 * taken once when it opens) and then open it with [openTasks]. Nothing is created until the sheet's Save. With no
 * [openTasks] (an imported archive, a screen with no Tasks link) there is nothing to do: only the cards' states.
 */
internal fun taskDraftActions(
    conversationId: String,
    marks: Map<String, TaskDraftMark>,
    taskIds: Set<String>?,
    dismiss: (String) -> Unit,
    openTasks: (() -> Unit)?,
): TaskDraftActions {
    val open = openTasks ?: return TaskDraftActions(marks = marks, taskIds = taskIds)
    return TaskDraftActions(
        marks = marks,
        taskIds = taskIds,
        review = { item ->
            val p = item.proposal
            TaskDraftLinks.open(TaskPrefill(p.name, p.prompt, p.intervalMinutes, p.timeOfDay, TaskOrigin(conversationId, item.callId, p.taintSources)))
            open()
        },
        dismiss = { item -> dismiss(item.callId) },
        openTasks = open,
        repeat = { text ->
            TaskDraftLinks.open(TaskPrefill("", text, origin = TaskOrigin(conversationId)))
            open()
        },
    )
}

/**
 * The card under a turn that proposed a scheduled task (task_draft): its name, schedule and the start of its
 * prompt, as plain text (the model wrote them, for the user to check), where it stands, and Review, which opens
 * the task sheet filled in. The task is only ever created by the sheet's Save. One drafted after the chat read
 * outside content says so, with what it read ([TaskProposal.taintSources]), as the sheet does.
 */
@Composable
internal fun TaskDraftCard(item: ChatItem.TaskDraft, modifier: Modifier = Modifier, state: TaskDraftState? = null) {
    val actions = LocalTaskDrafts.current
    val shown = state ?: actions.stateOf(item)
    LocusCard(modifier.fillMaxWidth().widthIn(max = ChatSizes.mediaCard), contentPadding = PaddingValues(0.dp)) {
        // Read as one: name, schedule, state, prompt and note; the buttons follow.
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            TaskDraftHeader(item.proposal, shown)
            Text(
                item.proposal.prompt,
                Modifier.padding(horizontal = Spacing.md).padding(top = Spacing.sm),
                style = LocusType.rowSupporting.directedBy(item.proposal.prompt),
                maxLines = PROMPT_LINES,
                overflow = TextOverflow.Ellipsis,
            )
            // Drafted after the chat read outside content: the same caution as a provider draft's review (#681).
            if (item.proposal.tainted) TaskDraftTaint(item.proposal.taintSources)
            SupportingText(
                stringResource(
                    when (shown) {
                        TaskDraftState.Waiting -> R.string.chat_taskdraft_waiting_note
                        TaskDraftState.Dismissed -> R.string.chat_taskdraft_dismissed_note
                        TaskDraftState.Saved -> R.string.chat_taskdraft_saved_note
                        TaskDraftState.Removed -> R.string.chat_taskdraft_removed_note
                    },
                ),
                Modifier.padding(horizontal = Spacing.md).padding(top = Spacing.sm),
            )
        }
        TaskDraftButtons(item, shown, actions)
    }
}

/** What outside content the drafting run had read, which could have written the prompt (docs/design/taint.md). */
@Composable
private fun TaskDraftTaint(sources: List<String>) {
    Banner(
        stringResource(R.string.chat_taskdraft_tainted, ProviderDrafts.describeSources(sources)),
        Tone.Caution,
        Modifier.padding(horizontal = Spacing.md).padding(top = Spacing.sm),
        title = stringResource(R.string.chat_taskdraft_tainted_title),
    )
}

/** The icon, name, "Task draft · Daily at 07:30" and the state's pill (under the name at a large font). */
@Composable
private fun TaskDraftHeader(proposal: TaskProposal, state: TaskDraftState) {
    val large = LocalDensity.current.fontScale >= LARGE_FONT
    val (pill, tone) = when (state) {
        TaskDraftState.Waiting -> stringResource(R.string.chat_taskdraft_needs_review) to Tone.Caution
        TaskDraftState.Dismissed -> stringResource(R.string.chat_taskdraft_dismissed) to Tone.Neutral
        TaskDraftState.Saved -> stringResource(R.string.chat_taskdraft_saved) to Tone.Live
        TaskDraftState.Removed -> stringResource(R.string.chat_taskdraft_removed) to Tone.Neutral
    }
    Row(Modifier.fillMaxWidth().padding(start = Spacing.md, end = Spacing.md, top = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
        IconTile(LocusIcons.Clock, tint = if (state == TaskDraftState.Waiting) Tone.Caution.onContainer() else MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(start = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            Text(proposal.name, style = LocusType.rowTitle.directedBy(proposal.name), maxLines = 2, overflow = TextOverflow.Ellipsis)
            SupportingText(stringResource(R.string.chat_taskdraft_kind, scheduleWords(proposal)), maxLines = 2)
            if (large) Box(Modifier.padding(top = Spacing.xxs)) { StatusPill(pill, tone) }
        }
        if (!large) StatusPill(pill, tone)
    }
}

/**
 * Review and Dismiss while it waits, Review anyway once dismissed, Open Tasks once saved, Review again once the task is gone. Where this chat can't
 * open Tasks (an imported archive, a screen with no Tasks link) there are no buttons at all, only the card.
 */
@Composable
private fun TaskDraftButtons(item: ChatItem.TaskDraft, state: TaskDraftState, actions: TaskDraftActions) {
    val review = actions.review
    val openTasks = actions.openTasks
    if (review == null && openTasks == null) {
        Box(Modifier.padding(bottom = Spacing.md))
        return
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.xs, vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
        when {
            state == TaskDraftState.Waiting && review != null -> {
                TextButton(onClick = { review(item) }) { Text(stringResource(R.string.chat_taskdraft_review)) }
                TextButton(onClick = { actions.dismiss(item) }) { Text(stringResource(R.string.chat_taskdraft_dismiss)) }
            }
            state == TaskDraftState.Dismissed && review != null ->
                TextButton(onClick = { review(item) }) { Text(stringResource(R.string.chat_taskdraft_review_anyway)) }
            state == TaskDraftState.Removed && review != null ->
                TextButton(onClick = { review(item) }) { Text(stringResource(R.string.chat_taskdraft_review_again)) }
            state == TaskDraftState.Saved && openTasks != null ->
                TextButton(onClick = openTasks) { Text(stringResource(R.string.chat_taskdraft_open_tasks)) }
        }
    }
}

/** "Daily at 7:30 AM", in the app's language and the phone's 12- or 24-hour clock; the period alone without a time. */
@Composable
private fun scheduleWords(p: TaskProposal): String {
    val period = scheduleText(p.intervalMinutes).asString()
    val at = p.timeOfDay ?: return period
    val time = android.text.format.DateUtils.formatDateTime(
        LocalContext.current,
        at * MINUTE_MS,
        android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_UTC,
    )
    return stringResource(R.string.chat_taskdraft_schedule_at, period, time)
}

private const val PROMPT_LINES = 3
private const val LARGE_FONT = 1.5f
private const val MINUTE_MS = 60_000L
