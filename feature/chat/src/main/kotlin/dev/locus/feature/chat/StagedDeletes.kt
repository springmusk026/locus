package dev.locus.feature.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * How long a staged delete waits for its Undo message to go away before it is committed anyway. The message going
 * away is the normal commit; this only backs up a lost message (a rotation, leaving the screen). It is long because a
 * message can wait behind another, or be shown longer by accessibility settings, and Undo must not outlive the delete.
 */
internal const val STAGED_DELETE_BACKSTOP_MS = 60_000L

/** How a committed delete ended, for the screen's message: chats that couldn't be deleted, and chats kept because they started working. */
internal data class DeleteOutcome(val failed: Int, val keptWorking: Int)

/**
 * The undo window of a delete from the chat list (docs/design/chat-selection.md). It lives in the chat list's view
 * model, not in the snackbar, so a rotation or leaving the screen neither commits a delete early nor cancels it. The
 * Undo message going away is the normal commit ([commit]); each [stage] also starts a backstop timer on [scope] that
 * commits the batch after [STAGED_DELETE_BACKSTOP_MS] unless it was undone, for a message that was lost. Undo is
 * offered only while its message shows, which is before the commit. Each chat is committed once ([commits]),
 * however many times it's asked.
 *
 * A chat that started working (running, or waiting for an approval) while staged is kept and listed again, since
 * stopping a run can't be undone; one that fails to delete is listed again too. [outcomes] says so. Not saved: after
 * a process death nothing is staged, and the chats are all still there.
 */
internal class StagedDeletes(
    private val scope: CoroutineScope,
    /** The chats listed now, hidden or not: one still listed after its delete failed. */
    private val listed: suspend () -> Set<String>,
    /** The chats working now: running, or waiting for an approval (an agent's question too). */
    private val working: suspend () -> Set<String>,
    /** Deletes these chats; a failure leaves a chat listed. */
    private val delete: suspend (List<String>) -> Unit,
) {
    private val _hidden = MutableStateFlow<Set<String>>(emptySet())

    /** Staged chats, hidden from the lists; a deleted chat stays here, so a list that hasn't caught up can't show it again. */
    val hidden: StateFlow<Set<String>> = _hidden

    private val _outcomes = MutableSharedFlow<DeleteOutcome>(extraBufferCapacity = 8)

    /** A commit that kept or failed to delete some chats; one that deleted all of them says nothing. */
    val outcomes: SharedFlow<DeleteOutcome> = _outcomes

    private val lock = Any()

    /** Each staged chat's window, shared by its batch; guarded by [lock]. */
    private val timers = HashMap<String, Job>()

    /** Each chat's commit once begun, completing with the chats it deleted; guarded by [lock]. */
    private val commits = HashMap<String, Deferred<Set<String>>>()

    /** Hides those of [ids] that are in [listedNow] and not staged already, and starts their window. Returns them. */
    fun stage(ids: Collection<String>, listedNow: Set<String>): List<String> = synchronized(lock) {
        val staged = ids.distinct().filter { it in listedNow && it !in _hidden.value }
        if (staged.isNotEmpty()) {
            _hidden.update { it + staged }
            val timer = scope.launch {
                delay(STAGED_DELETE_BACKSTOP_MS)
                commit(staged)
            }
            staged.forEach { timers[it] = timer }
        }
        staged
    }

    /** Lists the staged chats [ids] again, untouched, and returns them; a chat whose commit has begun can't come back. */
    fun undo(ids: Collection<String>): Set<String> {
        return synchronized(lock) {
            val back = ids.filter { it in _hidden.value && it !in commits }.toSet()
            back.forEach { id -> timers.remove(id)?.let { timer -> if (timer !in timers.values) timer.cancel() } }
            _hidden.update { it - back }
            back
        }
    }

    /**
     * Commits those of [ids] still staged, or joins the commit already begun for them: the timer and the snackbar may
     * both ask. Completes with how many of [ids] were deleted, by this call or an earlier one.
     */
    fun commit(ids: Collection<String>): Deferred<Int> {
        val wanted = ids.distinct()
        var fresh: Deferred<Set<String>>? = null
        val joined = synchronized(lock) {
            val claim = wanted.filter { it in _hidden.value && it !in commits }
            if (claim.isNotEmpty()) {
                // Started once out of the lock: the delete itself takes a while.
                val batch = scope.async(start = CoroutineStart.LAZY) { commitNow(claim) }
                claim.forEach { id ->
                    commits[id] = batch
                    timers.remove(id)
                }
                fresh = batch
            }
            wanted.mapNotNull { id -> commits[id]?.let { id to it } }
        }
        fresh?.start()
        return scope.async { joined.count { (id, batch) -> id in batch.await() } }
    }

    /**
     * Deletes the idle chats of [ids]. Whatever goes wrong, a chat not known to be deleted is treated as failed:
     * listed again, forgotten by [commits] and reported in [outcomes].
     */
    private suspend fun commitNow(ids: List<String>): Set<String> {
        var kept = emptyList<String>()
        var going = emptyList<String>()
        var failed = ids
        var deleted = emptySet<String>()
        try {
            val busy = working()
            val parts = ids.partition { it in busy }
            kept = parts.first
            going = parts.second
            failed = going
            if (going.isNotEmpty()) delete(going)
            val stillListed = listed()
            failed = going.filter { it in stillListed }
            deleted = going.toSet() - failed.toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Nothing is known to be deleted: failed holds every chat that wasn't kept.
            deleted = emptySet()
        } finally {
            val back = (kept + failed).toSet()
            synchronized(lock) {
                back.forEach { commits.remove(it) }
                _hidden.update { it - back }
            }
            if (back.isNotEmpty()) _outcomes.tryEmit(DeleteOutcome(failed = failed.size, keptWorking = kept.size))
        }
        return deleted
    }
}
