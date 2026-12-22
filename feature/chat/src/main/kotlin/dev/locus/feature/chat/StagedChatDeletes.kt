package dev.locus.feature.chat

import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.attention.ChatNotices
import dev.locus.core.data.attention.ChatPresence
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The chat list's undoable deletes (docs/design/chat-selection.md, "The undo window"): one [StagedDeletes] on the
 * application scope, shared by every chat list view model, and kept on disk across a process death ([store]). Back
 * on the chat list finishes the activity and clears its view model while the process lives on (#712); a window kept
 * in that view model went on without it, so the next chat list listed the staged chat again, offered no Undo, and
 * the old timer deleted it in front of the user. Here the hidden set, the list it is checked against ([StagedDeletes.seen]), the chats on screen
 * ([StagedDeletes.followPresence]), the backstop and the outcomes outlive any one view model, and a chat list that
 * comes back offers Undo again for each batch still in its window ([unoffered]).
 *
 * What is staged is written to [store] as it changes, so a process death in the window (the user swipes Locus away)
 * doesn't bring the chats back. LocusApplication builds this at every process start, so the next process reads it
 * first ([restore]) whether it starts from the launcher, a notification, a shortcut or a worker. A batch still in its
 * window is staged again for only the time it had left, and the next chat list offers its Undo. One whose window
 * has passed is staged again for [RESTORE_GRACE_MS] with no Undo, then committed by its backstop with the usual
 * checks and outcomes: the launch may be opening one of its chats, and a chat that comes on screen meanwhile is
 * undone ([StagedDeletes.followPresence]). Chats on screen already, or no longer listed, aren't staged again. Until
 * then the chat lists wait ([listed]), so a staged chat doesn't flash.
 */
@Singleton
class StagedChatDeletes @Inject constructor(
    @ApplicationScope private val scope: CoroutineScope,
    private val conversations: ConversationRepository,
    runner: AgentRunner,
    /** How a chat is deleted, shared with a task's run-chat retention. */
    private val deleter: ChatDeleter,
    /** Each chat's unsent composer text, which counts as the user's at the commit; null in tests that don't need it. */
    private val drafts: ChatDrafts? = null,
    /** Coding agents, whose working chats are kept at the commit; null in tests that don't need them. */
    external: ExternalAgents? = null,
    /** Deleted chats' finished and continue notifications, taken down with them; null in tests that don't need them. */
    private val notices: ChatNotices? = null,
    /** Where the staged deletes outlive the process; null keeps them in memory (tests that don't need it). */
    private val store: StagedDeleteStore? = null,
    /** Quotes waiting in a chat's composer, which are part of its draft (docs/design/quote-reply.md); null in tests that don't need them. */
    private val quotes: dev.locus.core.data.repository.QuoteDrafts? = null,
) {
    /** Only what the list shows of each run: running, or waiting for an approval, a coding agent's included. */
    private val runs = withAgentRuns(rowRuns(runner.states), external?.activity ?: flowOf(emptyMap()))

    /** The chats on screen ([ChatPresence.shown]); a test sets its own before [scope] first runs. */
    internal var presence: StateFlow<Set<String>> = ChatPresence.shown

    /** The ids of the list [listed] last passed on, for staging; null before the first. */
    @Volatile
    private var listedNow: Set<String>? = null

    private val staged = StagedDeletes(
        scope,
        listed = { conversations.listed.first().mapTo(HashSet()) { it.id } },
        // As deletePlan counts working chats: running, or waiting for an approval, a coding agent's included.
        working = { runs.first().filterValues { it.running || it.approval }.keys },
        delete = { deleteNow(it) },
        // As a task's run-chat retention checks (RunRetention.mayGoNow): a chat on screen, or with a new draft, is the user's.
        shown = { presence.value },
        // Quotes count as the draft's: a chat that got one since it was staged is the user's too.
        draftOf = { id -> dev.locus.core.data.repository.QuoteDrafts.draftKey(drafts?.get(id), quotes?.get(id).orEmpty()) },
        now = store?.now ?: System::currentTimeMillis,
    )

    /** Complete once the saved deletes are staged again ([restore]); the lists wait for it. */
    private val restored = CompletableDeferred<Unit>()

    /**
     * Each batch staged and still possibly in its window, with the snackbar host that offers its Undo (held weakly: a
     * host goes with its activity). Guarded by itself.
     */
    private val offers = ArrayList<Pair<StagedBatch, WeakReference<Any>?>>()

    /**
     * The listed chats ([ConversationRepository.listed]) for Home and the staged deletes: one query for both, running
     * only while Home is collecting or a delete is staged, so a chat write neither reads it twice nor with nothing to
     * show it. (Shortcuts, Projects and chat drafts still read their own.) Each list goes to [StagedDeletes.seen] here,
     * upstream of the sharing, so lists are seen once and in order: several collectors feeding seen() at their own pace
     * could show a deleted chat again. Nothing is replayed once nobody collects: the next collector waits for a list as
     * new as the database.
     */
    internal val listed: SharedFlow<List<Conversation>> = conversations.listed
        .onStart { restored.await() }
        .onEach { list ->
            val ids = list.mapTo(HashSet()) { it.id }
            listedNow = ids
            staged.seen(ids)
        }
        .shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    init {
        // A staged chat opened anywhere (its notification, a shortcut, a project's page) is the user's again (#669),
        // whether or not a chat list is there to see it. Before the restore, so a chat opened as it runs is seen.
        scope.launch { staged.followPresence(presence) }
        if (store == null) {
            restored.complete(Unit)
        } else {
            scope.launch {
                try {
                    // runCatching: a restore that fails stages nothing, rather than the app going down.
                    runCatching { restore(store) }.onFailure { if (it is CancellationException) throw it }
                } finally {
                    restored.complete(Unit)
                }
                // Each change in turn, the last one always: a write that waits behind another is replaced by a newer one.
                staged.saved.collect { store.save(it) }
            }
        }
        // While anything is staged or awaiting the list's catch-up, keep the list followed even with no chat list on
        // screen, so a chat deleted (or re-created) elsewhere in the window is seen before Undo or the backstop acts.
        scope.launch {
            staged.hidden.map { it.isNotEmpty() }.distinctUntilChanged().collectLatest { pending ->
                if (pending) listed.collect {}
            }
        }
    }

    /** Staged chats and deleted ones the list hasn't caught up with: every chat list leaves them out. */
    val hidden: StateFlow<Set<String>> = staged.hidden

    /** A commit that kept or failed to delete some chats, for the chat list's message; nobody hears one without a screen. */
    internal val outcomes: SharedFlow<DeleteOutcome> = staged.outcomes

    /** Stages those of [ids] listed now and not staged already, its Undo offered on [host] (see [unoffered]). */
    internal fun stage(ids: Collection<String>, host: Any?): StagedBatch {
        val batch = staged.stage(ids, listedNow.orEmpty())
        if (batch.isNotEmpty()) {
            notices?.clear(batch)
            synchronized(offers) { offers += batch to host?.let(::WeakReference) }
        }
        return batch
    }

    /**
     * The batches still in their window whose Undo [host] hasn't offered: their message was lost with an earlier host
     * (Back finished the activity, a rotation recreated it). Each counts as offered on [host] from now, and its backstop
     * starts again, so the new message's Undo has its whole window. Waits for a current list first ([listed]): a chat
     * deleted elsewhere while no chat list was there to see it has no window left to offer.
     */
    internal suspend fun unoffered(host: Any): List<StagedBatch> {
        listed.first()
        return offeredOn(host)
    }

    /** [unoffered] once the list is current. */
    private fun offeredOn(host: Any): List<StagedBatch> = synchronized(offers) {
        offers.retainAll { (batch, _) -> staged.stillStaged(batch).isNotEmpty() }
        offers.indices.mapNotNull { i ->
            val (batch, offeredOn) = offers[i]
            if (offeredOn?.get() === host) return@mapNotNull null
            offers[i] = batch to WeakReference(host)
            staged.stillStaged(batch, restart = true)
        }
    }

    /**
     * Stages again what [store] kept from the last process, those of its chats still listed and not on screen. A batch
     * still in its window ([STAGED_DELETE_BACKSTOP_MS] on the wall clock) has the time it had left, at least
     * [RESTORE_GRACE_MS], and is offered by [unoffered]. One whose window has passed, or whose commit had begun (saved
     * at 0), gets [RESTORE_GRACE_MS] and no Undo. A clock set back since can't make a window longer than a whole one.
     */
    private suspend fun restore(store: StagedDeleteStore) {
        val saved = store.load()
        if (saved.isEmpty()) return
        val ids = conversations.listed.first().mapTo(HashSet()) { it.id }
        listedNow = ids
        saved.forEach { kept ->
            val elapsed = (store.now() - kept.stagedAt).coerceIn(0, STAGED_DELETE_BACKSTOP_MS)
            val onScreen = presence.value
            val batch = staged.stage(
                kept.ids.filter { it !in onScreen }, ids,
                elapsedMs = elapsed.coerceAtMost(STAGED_DELETE_BACKSTOP_MS - RESTORE_GRACE_MS),
                draftsThen = kept.drafts,
            )
            if (batch.isEmpty()) return@forEach
            // One that came on screen between the look above and its staging, which followPresence saw too early to undo.
            staged.undo(batch.filter { it in presence.value })
            notices?.clear(batch)
            if (elapsed < STAGED_DELETE_BACKSTOP_MS) synchronized(offers) { offers += batch to null }
        }
    }

    /** See [StagedDeletes.undo]. */
    internal fun undo(ids: Collection<String>): Set<String> = staged.undo(ids)

    /** See [StagedDeletes.commit]. */
    internal fun commit(ids: Collection<String>): kotlinx.coroutines.Deferred<Int> = staged.commit(ids)

    /**
     * [deleteNow] on the application scope, for a screen that goes away once its chat is deleted (a coding agent's
     * chat deleted from its own screen): the screen's scope ending while the agent stops doesn't cut the delete
     * short, so the draft, lock entry and share copies still go. Completes with how many went; 0 when it failed.
     */
    internal fun deleteDetached(ids: Collection<String>): kotlinx.coroutines.Deferred<Int> = scope.async {
        // runCatching: reading the list can fail too (the database); the screen says so rather than the app going down.
        runCatching { deleteNow(ids) }.onFailure { if (it is CancellationException) throw it }.getOrDefault(0)
    }

    /**
     * Deletes [ids] (listed chats only) and returns how many went. One that fails (a database error) doesn't stop
     * the others or bring the app down: it stays listed, and the count says so.
     */
    internal suspend fun deleteNow(ids: Collection<String>): Int {
        val listed = conversations.listed.first().associateBy { it.id }
        val going = ids.distinct().mapNotNull { listed[it] }
        if (going.isEmpty()) return 0
        // Its notices go first too: a tap on one mid-delete would open a chat that's going.
        notices?.clear(going.map { it.id })
        val gone = supervisorScope {
            going.map { chat ->
                async {
                    // runCatching: a delete fails in many ways (the database, the agent's stop); each leaves its chat listed.
                    runCatching { deleter.delete(chat.id, chat.external) }
                        .onFailure { if (it is CancellationException) throw it }
                        .map { chat.id }.getOrNull()
                }
            }.mapNotNull { it.await() }
        }
        // Again once they're gone: stopping a run may have posted one.
        notices?.clear(gone)
        return gone.size
    }
}

/**
 * The least time a delete restored after a process death waits before its commit: this launch may be opening one of
 * its chats (a shortcut, a chat screen Android restores), and that chat's screen registers a moment later. As
 * LocusApplication waits before sweeping temporary chats.
 */
internal const val RESTORE_GRACE_MS = 10_000L
