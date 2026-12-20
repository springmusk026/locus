package dev.locus.feature.tasks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.tasks.TaskDraftLinks
import dev.locus.core.data.tasks.TaskOrigin
import dev.locus.core.data.tasks.TaskPrefill
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.ProviderDrafts
import dev.locus.core.model.ScheduleIntervals
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskDrafts
import dev.locus.core.model.TaskNotify

/**
 * A new task's sheet filled in from a chat (docs/design/scheduled-runs.md, "From a chat"): a user message's
 * "Repeat as a task" or a task_draft card's Review. The prompt is kept as written, for the user to read; the
 * title is the proposal's, or made from the prompt's first line. A period the sheet doesn't offer falls back
 * to its default, and a time of day is kept only on whole days. It notifies when there's news, like any new task.
 */
internal fun TaskDraft.Companion.prefilled(p: TaskPrefill, conditions: TaskConditions = TaskConditions()): TaskDraft {
    val interval = p.intervalMinutes?.takeIf { ScheduleIntervals.indexOf(it) >= 0 } ?: ScheduleIntervals.DEFAULT.minutes
    return TaskDraft(
        title = TaskDrafts.oneLine(p.title).take(TaskDrafts.MAX_NAME).trim().ifBlank { taskTitleFrom(p.prompt) },
        prompt = p.prompt,
        intervalMinutes = interval,
        conditions = conditions,
        mode = StartMode.SCHEDULE,
        firstRunAt = p.timeOfDay?.takeIf { it in 0 until DAY_MINUTES && runsOnDays(interval) },
        notify = TaskNotify.NEWS,
    )
}

/**
 * A task's name from what it does: [text]'s first non-blank line, spaces squeezed, cut to [max] characters at a
 * word boundary (mid-word only when the first word alone is that long) with "…" when it was cut.
 */
internal fun taskTitleFrom(text: String, max: Int = TITLE_MAX): String {
    val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().replace(SPACES, " ")
    if (line.length <= max) return line
    val cut = line.take(max).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
    // A cut right before a space ends on a whole word.
    val space = if (line.getOrNull(cut.length) == ' ') cut.length else cut.lastIndexOf(' ')
    val head = if (space >= max / 2) cut.substring(0, space) else cut
    return head.trimEnd(' ', ',', ';', ':', '.', '-', '–', '—') + "…"
}

/** Keeps a [TaskOrigin] across a rotation or the process being stopped, as the open sheet is, its taint sources too. */
internal val TaskOriginSaver = listSaver<TaskOrigin?, String>(
    save = { o -> o?.let { listOf(it.conversationId, it.callId.orEmpty()) + it.taintSources }.orEmpty() },
    restore = { v -> v.takeIf { it.size >= 2 }?.let { TaskOrigin(it[0], it[1].ifEmpty { null }, it.drop(2)) } },
)

/**
 * What the sheet's untrusted-input warning names (#681): the outside content the agent's draft was written after
 * reading, in the words a provider draft's review uses ("a web page and an email"). Null when there's nothing to
 * warn about: a user's own message, or a draft from a chat that had read nothing from outside.
 */
internal fun taintWarning(origin: TaskOrigin?): String? =
    origin?.takeIf { it.callId != null && it.taintSources.isNotEmpty() }?.let { ProviderDrafts.describeSources(it.taintSources) }

/**
 * Takes the chat's hand-off ([TaskDraftLinks]) when Tasks opens, or when one is set while it shows, and clears
 * it: [onPrefill] opens the sheet on it, with the default run conditions once [defaults] has read them (the
 * settings may not have loaded yet when Tasks opens). With none waiting, nothing changes.
 */
@Composable
internal fun TakeChatPrefill(defaults: suspend () -> TaskConditions, onPrefill: (TaskPrefill, TaskConditions) -> Unit) {
    val open by rememberUpdatedState(onPrefill)
    val read by rememberUpdatedState(defaults)
    LaunchedEffect(Unit) {
        TaskDraftLinks.requested.collect { waiting ->
            if (waiting != null) {
                val conditions = read()
                TaskDraftLinks.take()?.let { open(it, conditions) }
            }
        }
    }
}

/**
 * The line atop a sheet filled in from a chat: the user's own message, or, for the agent's draft, a caution to
 * read the prompt, since every run follows it as written, and a second one naming what outside content the chat
 * had read when the draft was made from it ([taintWarning]).
 */
@Composable
internal fun FromChatNote(origin: TaskOrigin) {
    if (origin.callId == null) {
        SupportingText(stringResource(R.string.tasks_sheet_from_message))
    } else {
        Banner(stringResource(R.string.tasks_sheet_from_agent), Tone.Caution, title = stringResource(R.string.tasks_sheet_from_agent_title))
        // Drafted after the chat read outside content, which could have written the prompt: the provider draft's caution.
        taintWarning(origin)?.let { read ->
            Banner(stringResource(R.string.tasks_sheet_tainted, read), Tone.Caution, title = stringResource(R.string.tasks_sheet_tainted_title))
        }
    }
}

private const val TITLE_MAX = 40
private const val DAY_MINUTES = 1_440
private val SPACES = Regex("\\s+")
