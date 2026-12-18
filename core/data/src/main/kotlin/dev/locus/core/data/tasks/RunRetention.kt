package dev.locus.core.data.tasks

import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.attention.ChatNotices
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.RunChatRow
import dev.locus.core.database.ScheduledTaskDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Run-chat retention (docs/design/scheduled-runs.md, "Run chats"): a task keeps its newest
 * [dev.locus.core.model.ScheduledTask.keepRuns] run chats the user never touched and the rest are deleted, the way
 * the chat list deletes a chat ([ChatDeleter]). A chat the user touched (replied in, pinned, renamed, locked) or that
 * waits for them (an approval, a question, a proposal in Needs you) is never deleted and isn't counted; a chat a run
 * writes to now is never deleted. After each run ([ScheduledRun]) and once at start-up ([pruneAll]).
 */
@Singleton
class RunRetention @Inject constructor(
    private val chats: ConversationDao,
    private val tasks: ScheduledTaskDao,
    private val settings: SettingsRepository,
    private val runner: AgentRunner,
    private val deleter: ChatDeleter,
    private val notices: ChatNotices?,
) {
    /** Applies task [taskId]'s retention; returns how many chats went. Nothing for a task that's gone. */
    suspend fun prune(taskId: String): Int {
        val task = tasks.get(taskId) ?: return 0
        return prune(task.id, task.keepRuns)
    }

    /**
     * Applies every task's retention (at start-up). A task whose chats fail to go doesn't stop the others. Chats of a
     * deleted task stay as they are: no task, no retention.
     */
    suspend fun pruneAll(): Int = tasks.observeAll().first().sumOf { task ->
        try {
            prune(task.id, task.keepRuns)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            0
        }
    }

    private suspend fun prune(taskId: String, keep: Int): Int {
        val going = if (keep <= KeepRuns.ALL) emptyList() else toDelete(taskId, keep)
        if (going.isEmpty()) return 0
        // Their notices go first, so a tap on one doesn't open a chat that's going; and again once they're gone.
        notices?.clear(going)
        val gone = going.count { id -> deleteIfStillRun(id, taskId) }
        notices?.clear(going)
        return gone
    }

    /** Which of [taskId]'s run chats go now ([runChatsToDelete]), with the locked chats and what runs now. */
    private suspend fun toDelete(taskId: String, keep: Int): List<String> {
        val locked = settings.current().appLock.lockedChats
        val states = runner.states.value
        return runChatsToDelete(chats.runChats(taskId).map { it.toRunChat(it.id in locked, states[it.id]) }, keep)
    }

    /** Deletes [id] unless the user touched it since the list was read, or a run took it meanwhile. */
    private suspend fun deleteIfStillRun(id: String, taskId: String): Boolean {
        val row = chats.get(id)
        val stillRun = row != null && row.runOfTaskId == taskId && !row.pinned && id !in settings.current().appLock.lockedChats &&
            runner.states.value[id]?.let(::busy) != true
        if (!stillRun) return false
        return try {
            deleter.delete(id, external = false)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Left for the next run or start-up.
            false
        }
    }

    companion object {
        /** User-role messages with words in them that a run writes itself: its prompt. */
        const val RUN_OWN_MESSAGES = 1

        /** Something in the chat waits for the user now: an approval card, a question, a queued message, a budget pause. */
        private fun waitsForUser(state: RunState): Boolean =
            state.approvals.isNotEmpty() || state.questions.isNotEmpty() || state.queued.isNotEmpty() || state.budgetPause != null || state.parked != null

        /** A run turn, or anything waiting on the user, in the chat now. */
        internal fun busy(state: RunState): Boolean = state.running || waitsForUser(state)

        internal fun RunChatRow.toRunChat(locked: Boolean, state: RunState?): RunChat = RunChat(
            id = id,
            touched = pinned || locked || userMessages > RUN_OWN_MESSAGES || waiting || (state != null && waitsForUser(state)),
            inFlight = inFlight || state?.running == true,
        )
    }
}
