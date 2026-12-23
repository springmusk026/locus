package dev.locus.core.data.tasks

import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.attention.ChatNotices
import dev.locus.core.data.attention.ChatPresence
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.RUN_CHAT_BATCH
import dev.locus.core.database.RUN_OWN_USER_MESSAGES
import dev.locus.core.database.RunChatRow
import dev.locus.core.database.ScheduledTaskDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Run-chat retention (docs/design/scheduled-runs.md, "Run chats"): a task keeps its newest
 * [dev.locus.core.model.ScheduledTask.keepRuns] run chats the user never touched and the rest are deleted
 * ([ChatDeleter.deleteRunChats]). A chat the user touched (replied in, pinned, renamed, locked, left a draft in) or
 * that waits for them is never deleted and isn't counted. That is an approval, a question, any proposal Needs you still
 * shows (not dismissed, not DONE or DECLINED: also a failed, interrupted or stale one, which goes with its chat). A
 * chat a run writes to now, one on screen, and the chat any task points at as its last result (`lastConversationId`:
 * an unread result a later no-news run didn't replace, "Open last run") are never deleted either, but count as one of
 * the newest.
 *
 * After each run ([pruneSoon], on the app's scope: never inside the worker, whose stop must find its marker as the run
 * left it) and once at start-up ([pruneAll]). One prune at a time ([lock]).
 */
@Singleton
class RunRetention @Inject constructor(
    private val chats: ConversationDao,
    private val tasks: ScheduledTaskDao,
    private val settings: SettingsRepository,
    private val runner: AgentRunner,
    private val deleter: ChatDeleter,
    private val notices: ChatNotices?,
    private val drafts: ChatDrafts?,
    @ApplicationScope private val scope: CoroutineScope,
    /** Quotes waiting in a chat's composer are part of its draft (docs/design/quote-reply.md). */
    private val quotes: dev.locus.core.data.repository.QuoteDrafts? = null,
    /** Whether this database's links from before v25 were checked ([releaseRenamed]). */
    private val checked: RunChatsChecked = RunChatsChecked(null),
) {
    /** The chats on screen now; replaced in tests. */
    internal var onScreen: () -> Set<String> = { ChatPresence.shown.value }

    /** Every prune, after a run or at start-up, one at a time. */
    private val lock = Mutex()

    /** Prunes [pruneSoon] started and that haven't ended, for [settle]. */
    private val pending: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    /**
     * Applies task [taskId]'s retention soon, on the app's scope: a run calls this once its end is recorded and its
     * marker released, and returns without waiting. A failure is left there (the next run or start-up tries again).
     */
    fun pruneSoon(taskId: String): Job {
        val job = scope.launch(Dispatchers.IO) {
            try {
                prune(taskId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Tried again after the next run and at start-up.
            }
        }
        pending += job
        job.invokeOnCompletion { pending -= job }
        return job
    }

    /**
     * Waits for the prunes [pruneSoon] started (tests). Snapshots with [ArrayList], which copies through the set's
     * own toArray: Kotlin's toList reads the size, then calls first(), and throws if a prune finished in between.
     */
    internal suspend fun settle() = ArrayList(pending).joinAll()

    /** Applies task [taskId]'s retention; returns how many chats went. Nothing for a task that's gone. */
    suspend fun prune(taskId: String): Int = lock.withLock {
        releaseRenamed()
        val task = tasks.get(taskId) ?: return@withLock 0
        pruneLocked(task.id, task.keepRuns)
    }

    /**
     * Applies every task's retention (at start-up). A task whose chats fail to go doesn't stop the others. Chats of a
     * deleted task stay as they are: no task, no retention.
     */
    suspend fun pruneAll(): Int = lock.withLock {
        releaseRenamed()
        tasks.observeAll().first().sumOf { task ->
            try {
                pruneLocked(task.id, task.keepRuns)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                0
            }
        }
    }

    /**
     * Once per database, before anything is deleted: gives back the chats the upgrade to database v25 linked to a task
     * by how their title starts although the user had changed the rest of it ([RunTitles.changed], #856). A failure
     * stops the prune, and the next one tries again. Doing it again is safe: it only ever unlinks, and a chat unlinked
     * needlessly (its task was renamed since) is just kept.
     */
    private suspend fun releaseRenamed() {
        if (checked.done()) return
        val names = tasks.observeAll().first().associate { it.id to it.title }
        val titles = RunTitles()
        val renamed = chats.linkedRuns().filter { titles.changed(it.title, names[it.runOfTaskId]) }.map { it.id }
        renamed.chunked(RUN_CHAT_BATCH).forEach { chats.detachRuns(it) }
        checked.markDone()
    }

    private suspend fun pruneLocked(taskId: String, keep: Int): Int {
        val candidates = if (keep <= KeepRuns.ALL) emptyList() else toDelete(taskId, keep)
        // Checked again just before the rows go: a chat opened, locked, written in or started meanwhile stays.
        val titles = RunTitles()
        val going = candidates.filter { mayGoNow(it) && namedByLocus(it, titles) }
        if (going.isEmpty()) return 0
        // Their notices go first, so a tap on one doesn't open a chat that's going; and again once they're gone.
        notices?.clear(going)
        val gone = deleter.deleteRunChats(taskId, going)
        notices?.clear(going)
        return gone.count { it in going }
    }

    /** Which of [taskId]'s run chats go now ([runChatsToDelete]), with what lives outside the database. */
    private suspend fun toDelete(taskId: String, keep: Int): List<String> {
        val locked = settings.current().appLock.lockedChats
        val states = runner.states.value
        val shown = onScreen()
        val rows = chats.runChats(taskId).map { row ->
            row.toRunChat(locked = row.id in locked, state = states[row.id], drafted = hasDraft(row.id), shown = row.id in shown)
        }
        return runChatsToDelete(rows, keep)
    }

    private fun hasDraft(id: String): Boolean = drafts?.get(id)?.isNotBlank() == true || quotes?.has(id) == true

    /**
     * A second check of the name, should a chat [releaseRenamed] was to give back still be linked: one whose title
     * starts as a run's but doesn't end in a date is the user's and stays (#856).
     */
    private suspend fun namedByLocus(id: String, titles: RunTitles): Boolean = chats.get(id)?.let { titles.namedByLocus(it.title) } == true

    /** What the database can't check in the delete itself: the lock, the screen, the draft and the runner. */
    private suspend fun mayGoNow(id: String): Boolean =
        id !in settings.current().appLock.lockedChats && id !in onScreen() && !hasDraft(id) && runner.states.value[id]?.let(::busy) != true

    companion object {
        /** Something in the chat waits for the user now: an approval card, a question, a queued message, a budget pause. */
        private fun waitsForUser(state: RunState): Boolean =
            state.approvals.isNotEmpty() || state.questions.isNotEmpty() || state.queued.isNotEmpty() || state.budgetPause != null || state.parked != null

        /** A run turn, or anything waiting on the user, in the chat now. */
        internal fun busy(state: RunState): Boolean = state.running || waitsForUser(state)

        /**
         * [drafted]: the user left unsent text in it, which makes it theirs. [shown]: it's on screen: not deleted under
         * the user, and counted, as one of the newest is.
         */
        internal fun RunChatRow.toRunChat(locked: Boolean, state: RunState?, drafted: Boolean = false, shown: Boolean = false): RunChat = RunChat(
            id = id,
            touched = pinned || locked || drafted || userMessages > RUN_OWN_USER_MESSAGES || waiting || (state != null && waitsForUser(state)),
            inFlight = inFlight || shown || state?.running == true,
        )
    }
}
