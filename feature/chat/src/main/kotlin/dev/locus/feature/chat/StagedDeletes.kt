package dev.locus.feature.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * How long a staged delete waits for its Undo message to go away before it is committed anyway. The message going
 * away is the normal commit; this only backs up a lost message (a rotation, leaving the screen). It is long because a
 * message can wait behind another, or be shown longer by accessibility settings, and Undo must not outlive the delete.
 */
internal const val STAGED_DELETE_BACKSTOP_MS = 60_000L

/**
 * How a committed delete ended, for the screen's message: chats that couldn't be deleted, chats kept because they
 * started working, and chats kept because the user opened them meanwhile ([keptInUse]: on screen, or a new draft).
 */
internal data class DeleteOutcome(val failed: Int, val keptWorking: Int, val keptInUse: Int = 0)

/**
 * The chats one [StagedDeletes.stage] call hid, as a list of their ids, with the [token] of that staging. A chat undone
 * because it was opened can be staged again while the first staging's message or timer is still pending; Undo and
 * the commit given this batch act only on chats still staged by it, so an old message can't cut a newer window short.
 */
internal class StagedBatch(val ids: List<String>, val token: Long) : List<String> by ids {
    override fun equals(other: Any?): Boolean = ids == other
    override fun hashCode(): Int = ids.hashCode()
    override fun toString(): String = ids.toString()
}

/** The staging token of [ids] when they are a [StagedBatch]; null (any staging) for plain ids. */
private fun tokenOf(ids: Collection<String>): Long? = (ids as? StagedBatch)?.token

/**
 * Commits a batch with [commit] once [waitMs] has passed, unless the returned job is cancelled first.
 * [commit] is given that job: a cancel that comes once the wait is over no longer stops it, so the commit checks it is
 * still the chats' timer.
 */
private fun CoroutineScope.backstop(waitMs: Long = STAGED_DELETE_BACKSTOP_MS, commit: (Job) -> Unit): Job = launch {
    delay(waitMs)
    commit(coroutineContext.job)
}

/**
 * The chats of [ids] the user went back to: on screen now ([onScreen]), or with a draft that isn't blank and isn't the
 * one they had when staged ([draftsThen]).
 */
private fun inUse(ids: List<String>, onScreen: Set<String>, draftsThen: Map<String, String?>, draftOf: (String) -> String?): List<String> =
    ids.filter { id -> id in onScreen || draftOf(id)?.takeIf { it.isNotBlank() }?.let { it != draftsThen[id] } == true }

/**
 * The undo window of a delete from the chat list (docs/design/chat-selection.md). It lives on the application scope
 * in [StagedChatDeletes] (and on disk through [saved]), not in the snackbar or the chat list's view model, so a rotation, leaving the screen or Back
 * finishing the activity neither commits a delete early nor cancels it, and the next chat list finds it. The
 * Undo message going away is the normal commit ([commit]); each [stage] also starts a backstop timer on [scope] that
 * commits the batch after [STAGED_DELETE_BACKSTOP_MS] unless it was undone, for a message that was lost. Undo is
 * offered only while its message shows, which is before the commit. Each chat is committed once ([commits]),
 * however many times it's asked.
 *
 * A staged chat is only hidden from the chat list's own lists: a notification, a home-screen shortcut, a project's
 * page or Needs you can still open it. One opened while [followPresence] watches is undone at once.
 * At the commit, a chat that started working (running, or waiting for an approval) is kept and listed again, since
 * stopping a run can't be undone; so is one on screen or with a draft typed since it was staged (opened while nobody
 * watched), so a chat is never deleted under the user; one that fails to delete is listed again too. [outcomes] says
 * so.
 *
 * What is staged is kept in [saved], each batch with the wall-clock time ([now]) its window began or last started
 * again, for [StagedChatDeletes] to write to disk: a process that dies in the window doesn't bring the chats back.
 * The next process stages them again with the time already gone ([stage]'s elapsedMs) and the drafts they had then.
 */
internal class StagedDeletes(
    private val scope: CoroutineScope,
    /** The chats listed now, hidden or not: one still listed after its delete failed. */
    private val listed: suspend () -> Set<String>,
    /** The chats working now: running, or waiting for an approval (an agent's question too). */
    private val working: suspend () -> Set<String>,
    /** Deletes these chats; a failure leaves a chat listed. */
    private val delete: suspend (List<String>) -> Unit,
    /** The chats on screen now ([dev.locus.core.data.attention.ChatPresence.shown]). */
    private val shown: () -> Set<String> = { emptySet() },
    /** A chat's unsent draft now ([dev.locus.core.data.repository.ChatDrafts]), or null. */
    private val draftOf: (String) -> String? = { null },
    /** The wall clock, for [saved]'s window times. */
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    /** The chats in their undo window, each with the token of the [stage] call that hid it; guarded by [lock]. */
    private val staged = HashMap<String, Long>()

    /** The last [StagedBatch.token] given; guarded by [lock]. */
    private var lastToken = 0L

    /** Each staged chat's draft as it was staged, to tell a draft typed since; guarded by [lock]. */
    private val stagedDrafts = HashMap<String, String?>()

    /** When each staging's window began or last started again ([stillStaged]), by token, on [now]; guarded by [lock]. */
    private val windowStart = HashMap<Long, Long>()

    /**
     * Chats deleted that the list may still show: kept hidden until [seen] gets a list without them, so a list that
     * hasn't caught up can't flash one; guarded by [lock].
     */
    private val deleted = HashSet<String>()

    /**
     * Chats deleted that a list has already been seen without. Still hidden, since another list may not have caught
     * up yet; listed again once [seen] gets one with them (a re-import or a restored backup brings the same id back).
     * Guarded by [lock].
     */
    private val gone = HashSet<String>()

    /** The chats in the list [seen] last got; null before the first. Guarded by [lock]. */
    private var lastSeen: Set<String>? = null

    /** Chats undone because they were opened ([followPresence]): a later Undo counts them as brought back. Guarded by [lock]. */
    private val reopened = HashSet<String>()

    private val _hidden = MutableStateFlow<Set<String>>(emptySet())

    /** Staged chats, hidden from the lists, and deleted ones until the list has caught up with their delete ([seen]). */
    val hidden: StateFlow<Set<String>> = _hidden

    private val _outcomes = MutableSharedFlow<DeleteOutcome>(extraBufferCapacity = 8)

    /** A commit that kept or failed to delete some chats; one that deleted all of them says nothing. */
    val outcomes: SharedFlow<DeleteOutcome> = _outcomes

    private val _saved = MutableStateFlow<List<SavedBatch>>(emptyList())

    /**
     * The staged chats as they would be restored after a process death, one entry per staging. A chat whose commit has
     * begun has a window time of 0, so the next process commits it at once rather than offering its Undo again.
     */
    val saved: StateFlow<List<SavedBatch>> = _saved

    /** Runs as a backstop timer has waited out its window, before it commits; tests start the window again here. */
    internal var beforeBackstopCommit: () -> Unit = {}

    /** Each staged chat's window, shared by its batch; guarded by [lock]. */
    private val timers = HashMap<String, Job>()

    /** Each chat's commit once begun, completing with the chats it deleted; guarded by [lock]. */
    private val commits = HashMap<String, Deferred<Set<String>>>()

    /**
     * Hides those of [ids] that are in [listedNow] and not hidden already, and starts their window. Returns them.
     * A batch restored after a process death gives the time its window had already run ([elapsedMs]), so its backstop
     * waits only for the rest, and its chats' drafts as they were staged ([draftsThen]).
     */
    fun stage(
        ids: Collection<String>,
        listedNow: Set<String>,
        elapsedMs: Long = 0,
        draftsThen: Map<String, String>? = null,
    ): StagedBatch = synchronized(lock) {
        // As new as any list [seen] got, so it counts as one: a deleted chat missing from it has been caught up with.
        seen(listedNow)
        val batch = StagedBatch(ids.distinct().filter { it in listedNow && it !in _hidden.value }, ++lastToken)
        if (batch.isNotEmpty()) {
            batch.forEach { staged[it] = batch.token }
            batch.forEach { stagedDrafts[it] = if (draftsThen != null) draftsThen[it] else draftOf(it) }
            reopened -= batch.ids.toSet()
            val elapsed = elapsedMs.coerceIn(0, STAGED_DELETE_BACKSTOP_MS)
            windowStart[batch.token] = now() - elapsed
            publish()
            val timer = scope.backstop(STAGED_DELETE_BACKSTOP_MS - elapsed) { job -> beforeBackstopCommit(); commit(batch, by = job) }
            batch.forEach { timers[it] = timer }
        }
        batch
    }

    /**
     * The chats of [batch] still staged by it, in a batch of its own token: none once each was undone, opened, committed
     * or staged again. With [restart], their backstop starts again from now, for a new Undo message offered for them
     * (the screen came back after its message was lost), so that message's Undo isn't cut short by the old timer.
     */
    fun stillStaged(batch: StagedBatch, restart: Boolean = false): StagedBatch = synchronized(lock) {
        val left = StagedBatch(batch.ids.filter { staged[it] == batch.token && it !in commits }, batch.token)
        if (restart && left.isNotEmpty()) {
            left.forEach(::dropTimer)
            val timer = scope.backstop { job -> beforeBackstopCommit(); commit(left, by = job) }
            left.forEach { timers[it] = timer }
            windowStart[batch.token] = now()
            publish()
        }
        left
    }

    /**
     * Lists the staged chats [ids] again, untouched, and returns them; a chat whose commit has begun can't come back.
     * A chat already undone because it was opened counts as brought back, once. Given a [StagedBatch], only chats
     * still staged by it come back.
     */
    fun undo(ids: Collection<String>): Set<String> = synchronized(lock) {
        undoStaged(ids, tokenOf(ids)) + ids.filter { reopened.remove(it) }
    }

    /** [undo] of the chats still staged (by [token]'s staging, when given); guarded by [lock]. */
    private fun undoStaged(ids: Collection<String>, token: Long?): Set<String> {
        val back = ids.filter { it in staged && it !in commits && (token == null || staged[it] == token) && lastSeen?.contains(it) != false }.toSet()
        back.forEach(::dropTimer)
        staged -= back
        stagedDrafts -= back
        publish()
        return back
    }

    /**
     * Undoes each staged chat as it comes on screen in [shown] (a notification's tap, a shortcut, a project's page),
     * for as long as this collects: a chat opened is the user's again. One already on screen when this starts, or
     * when it was staged (a chat beside home, closing), isn't "coming on screen"; the commit's own check covers it.
     */
    suspend fun followPresence(shown: Flow<Set<String>>) {
        var before: Set<String>? = null
        shown.collect { now ->
            val opened = before?.let { now - it }.orEmpty()
            before = now
            if (opened.isEmpty()) return@collect
            synchronized(lock) { reopened += undoStaged(opened, token = null) }
        }
    }

    /**
     * The chats listed now, as the lists get them: a deleted chat missing from it has been caught up with, and a
     * caught-up one back in it (re-imported, restored) is shown again and can be staged again.
     */
    fun seen(listedNow: Set<String>) {
        synchronized(lock) {
            lastSeen = listedNow
            gone += deleted.filter { it !in listedNow }
            deleted.retainAll(listedNow)
            // A staged chat deleted by something else (a task's run-chat retention, #679) has no window left: Undo
            // can't bring it back, so it says "too late". Hidden as a deleted one is, until it comes back.
            val vanished = staged.keys.filter { it !in listedNow && it !in commits }
            vanished.forEach(::dropTimer)
            staged -= vanished
            stagedDrafts -= vanished
            gone += vanished
            val back = gone.filter { it in listedNow }.toSet()
            if (back.isEmpty()) {
                if (vanished.isNotEmpty()) publish()
                return
            }
            gone -= back
            // Its finished commit is forgotten too, so it can be staged, undone and committed again.
            commits -= back
            publish()
        }
    }

    /**
     * Commits those of [ids] still staged, or joins the commit already begun for them: the timer and the snackbar may
     * both ask. Completes with how many of [ids] were deleted, by this call or an earlier one. A chat not staged (undone,
     * opened, never staged) is left alone; given a [StagedBatch], so is a chat staged again since by a later [stage].
     * A backstop timer passes itself as [by], and commits only the chats it is still the timer of: one whose window
     * started again ([stillStaged]) has a new timer, and the old one may have woken before its cancel came.
     */
    fun commit(ids: Collection<String>, by: Job? = null): Deferred<Int> {
        val wanted = ids.distinct()
        val token = tokenOf(ids)
        var fresh: Deferred<Set<String>>? = null
        val joined = synchronized(lock) {
            val claim = wanted.filter {
                it in staged && it !in commits && (token == null || staged[it] == token) && (by == null || timers[it] === by)
            }
            if (claim.isNotEmpty()) {
                // Started once out of the lock: the delete itself takes a while.
                val batch = scope.async(start = CoroutineStart.LAZY) { commitNow(claim) }
                claim.forEach { id ->
                    commits[id] = batch
                    dropTimer(id)
                }
                fresh = batch
                publish()
            }
            wanted.mapNotNull { id -> commits[id]?.let { id to it } }
        }
        fresh?.start()
        return scope.async { joined.count { (id, batch) -> id in batch.await() } }
    }

    /**
     * Deletes the idle chats of [ids] nobody went back to. Whatever goes wrong, a chat not known to be deleted is
     * treated as failed: listed again, forgotten by [commits] and reported in [outcomes].
     */
    private suspend fun commitNow(ids: List<String>): Set<String> {
        var kept = emptyList<String>()
        var used = emptyList<String>()
        var failed = ids
        var deletedNow = emptySet<String>()
        try {
            val busy = working()
            kept = ids.filter { it in busy }
            val idle = ids - kept.toSet()
            used = inUse(idle, shown(), synchronized(lock) { idle.associateWith { stagedDrafts[it] } }, draftOf)
            val going = ids - kept.toSet() - used.toSet()
            failed = going
            if (going.isNotEmpty()) delete(going)
            val stillListed = listed()
            failed = going.filter { it in stillListed }
            deletedNow = going.toSet() - failed.toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Nothing is known to be deleted: failed holds every chat that wasn't kept.
            deletedNow = emptySet()
        } finally {
            settle(ids, deletedNow)
            if (kept.size + used.size + failed.size > 0) {
                _outcomes.tryEmit(DeleteOutcome(failed = failed.size, keptWorking = kept.size, keptInUse = used.size))
            }
        }
        return deletedNow
    }

    /** Ends [ids]' window: [deletedNow] stay hidden until the list catches up ([seen]); the rest are listed again. */
    private fun settle(ids: List<String>, deletedNow: Set<String>) {
        synchronized(lock) {
            // A deleted chat's commit stays, so asking again counts it as deleted; the rest can be staged again.
            ids.filter { it !in deletedNow }.forEach { commits.remove(it) }
            staged -= ids.toSet()
            stagedDrafts -= ids.toSet()
            // A list already seen without one has caught up: it waits only to be listed again.
            val seenNow = lastSeen
            deletedNow.forEach { id -> if (seenNow != null && id !in seenNow) gone += id else deleted += id }
            publish()
        }
    }

    /** Forgets [id]'s window timer, and stops it once no chat of its batch waits on it; guarded by [lock]. */
    private fun dropTimer(id: String) {
        timers.remove(id)?.let { timer -> if (timer !in timers.values) timer.cancel() }
    }

    /** What the lists leave out, and what is staged for [saved]: guarded by [lock]. */
    private fun publish() {
        _hidden.value = staged.keys + deleted + gone
        windowStart.keys.retainAll(staged.values.toSet())
        _saved.value = staged.keys.groupBy { staged.getValue(it) to (it in commits) }.map { (key, ids) ->
            val (token, committing) = key
            val drafts = ids.mapNotNull { id -> stagedDrafts[id]?.let { id to it } }.toMap()
            SavedBatch(ids.sorted(), stagedAt = if (committing) 0L else windowStart[token] ?: now(), drafts = drafts)
        }.sortedBy { it.stagedAt }
    }
}
