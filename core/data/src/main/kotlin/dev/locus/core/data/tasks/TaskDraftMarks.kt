package dev.locus.core.data.tasks

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** What the user did with a task_draft card: dismissed it, or saved the task it proposed. */
sealed interface TaskDraftMark {
    data object Dismissed : TaskDraftMark

    data class Saved(val taskId: String) : TaskDraftMark
}

/**
 * Where each task_draft card stands (docs/design/scheduled-runs.md, "From a chat"), without a database
 * column: a small preferences file like [TaskTimes], keyed by `<conversation id>/<call id>` ([TaskOrigin]),
 * holding `DISMISSED` or `SAVED:<task id>`. A card with no mark waits for review. Only taps in the app write
 * it (Dismiss on the card, Save on the task sheet), and it changes nothing about tasks: a lost or edited file
 * only shows a card as waiting again. A restored backup comes without it. Entries of deleted chats stay, a
 * few bytes each; nothing reads them.
 *
 * Nothing is opened or read until the first use of [forChat], [dismiss], [saved] or [marks], and every one of them
 * does its first read on the caller's thread: call them off Main (the chat collects [forChat] with `flowOn`,
 * the Tasks screen saves on its IO dispatcher). A null [prefs] keeps the marks in memory (tests).
 */
@Singleton
class TaskDraftMarks private constructor(private val prefs: Lazy<SharedPreferences?>) {
    constructor(prefs: SharedPreferences?) : this(lazyOf(prefs))

    @Inject constructor(@ApplicationContext context: Context) :
        this(lazy { context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE) })

    private val state = lazy { MutableStateFlow(load()) }

    /** Every mark, by `<conversation id>/<call id>`. The first call loads the file: not on the main thread. */
    val marks: StateFlow<Map<String, TaskDraftMark>> get() = state.value

    /** [conversationId]'s marks, by call id. Cold: the file is loaded when this is collected. */
    fun forChat(conversationId: String): Flow<Map<String, TaskDraftMark>> {
        val prefix = "$conversationId$SEPARATOR"
        return flow { emitAll(state.value) }
            .map { all -> all.filterKeys { it.startsWith(prefix) }.mapKeys { (k, _) -> k.removePrefix(prefix) } }
            .distinctUntilChanged()
    }

    /** Dismiss on a card. A saved draft stays saved. */
    fun dismiss(conversationId: String, callId: String) {
        val key = key(conversationId, callId)
        if (marks.value[key] is TaskDraftMark.Saved) return
        write(key, TaskDraftMark.Dismissed)
    }

    /** The task sheet saved the task [taskId] that the card [callId] in [conversationId] proposed. */
    fun saved(conversationId: String, callId: String, taskId: String) = write(key(conversationId, callId), TaskDraftMark.Saved(taskId))

    @Synchronized
    private fun write(key: String, mark: TaskDraftMark) {
        state.value.update { it + (key to mark) }
        prefs.value?.edit()?.putString(key, encode(mark))?.apply()
    }

    private fun load(): Map<String, TaskDraftMark> =
        prefs.value?.all.orEmpty().mapNotNull { (k, v) -> (v as? String)?.let(::decode)?.let { k to it } }.toMap()

    private fun key(conversationId: String, callId: String) = "$conversationId$SEPARATOR$callId"

    private fun encode(mark: TaskDraftMark) = when (mark) {
        TaskDraftMark.Dismissed -> DISMISSED
        is TaskDraftMark.Saved -> "$SAVED${mark.taskId}"
    }

    private fun decode(value: String): TaskDraftMark? = when {
        value == DISMISSED -> TaskDraftMark.Dismissed
        value.startsWith(SAVED) -> value.removePrefix(SAVED).takeIf { it.isNotEmpty() }?.let(TaskDraftMark::Saved)
        else -> null
    }

    private companion object {
        const val FILE = "task_draft_marks"
        const val SEPARATOR = "/"
        const val DISMISSED = "DISMISSED"
        const val SAVED = "SAVED:"
    }
}
