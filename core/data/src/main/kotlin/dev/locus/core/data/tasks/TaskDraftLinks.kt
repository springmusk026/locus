package dev.locus.core.data.tasks

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * Where a task filled in from a chat came from: the chat, and the task_draft call it proposed
 * ([callId], `<message id>:<call id>`, as call ids alone repeat in older chats), or null for a user
 * message's "Repeat as a task". [taintSources]: the outside content the drafting run had read
 * ([dev.locus.core.model.TaskProposal.taintSources]), for the sheet's warning; empty for a message or an untainted draft.
 */
data class TaskOrigin(val conversationId: String, val callId: String? = null, val taintSources: List<String> = emptyList())

/**
 * A new task's fields from a chat (docs/design/scheduled-runs.md, "From a chat"): what the task sheet opens
 * with. [title] may be blank (the sheet makes one from [prompt]); [intervalMinutes] null keeps the sheet's
 * default; [timeOfDay] is minutes after local midnight, null to start right after saving.
 */
data class TaskPrefill(
    val title: String,
    val prompt: String,
    val intervalMinutes: Long? = null,
    val timeOfDay: Int? = null,
    val origin: TaskOrigin? = null,
)

/**
 * The hand-off from a chat to Tasks: "Repeat as a task" on a message, or Review on a task_draft card, sets
 * it and opens Tasks, which takes it once ([take]) and opens a new task's sheet on it. Process-local and
 * one-shot, like [dev.locus.core.data.providers.ProviderDraftLinks]: only a tap sets it, taking it clears it,
 * and nothing is created until the sheet's Save.
 */
object TaskDraftLinks {
    private val _requested = MutableStateFlow<TaskPrefill?>(null)
    val requested: StateFlow<TaskPrefill?> = _requested.asStateFlow()

    fun open(prefill: TaskPrefill) {
        _requested.value = prefill
    }

    /** The waiting prefill, cleared; null when there's none. */
    fun take(): TaskPrefill? = _requested.getAndUpdate { null }

    fun clear() {
        _requested.value = null
    }
}
