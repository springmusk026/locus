package dev.locus.core.data.repository

import dev.locus.core.agent.SavedOutput
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.browser.AgentBrowser
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.attention.ChatNotices
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.data.export.ShareCopies
import dev.locus.core.data.lock.AppLock
import dev.locus.core.model.FileTrees
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * Deletes one chat the way the chat list does (#338), for the list, a task's run-chat retention
 * (docs/design/scheduled-runs.md, "Run chats") and temporary chats: its run and helpers stop first, then its rows go
 * with its helper chats ([ConversationRepository.deleteRows]), then everything kept beside them ([forget]): approvals
 * and other settings, kept browser pages, on-device caches, draft and quotes, queued messages, edit histories, lock
 * entry, notices, a coding agent's files, and the copies shared to other apps, except those young enough for another
 * app to be reading them ([ShareCopies.READ_GRACE_MS]), which go once they're past it (#747). Launcher shortcuts
 * follow the chat list on their own. An external agent's chat goes through [ExternalAgents], which stops its agent.
 *
 * A delete ends whole ([deleting]): [notes] keeps what is under way, and the next start finishes what this process
 * couldn't ([finishCutShort]). Null dependencies are left out (tests that don't need them).
 */
class ChatDeleter @Inject constructor(
    private val conversations: ConversationRepository,
    private val runner: AgentRunner,
    private val browser: AgentBrowser?,
    private val drafts: ChatDrafts?,
    private val external: ExternalAgents?,
    private val appLock: AppLock?,
    private val shareCopies: ShareCopies? = null,
    /** The quotes waiting in its composer (docs/design/quote-reply.md), part of its draft. */
    private val quotes: QuoteDrafts? = null,
    private val notes: ChatDeleteNotes? = null,
    private val notices: ChatNotices? = null,
    private val changes: ChangeRepository? = null,
    private val workspace: Workspace? = null,
    @param:IoDispatcher private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun delete(id: String, external: Boolean) {
        val agents = this.external
        deleting(external) { begin ->
            if (external && agents != null) {
                agents.delete(id) {
                    begin(listOf(id))
                    conversations.deleteRows(id)
                }
            } else {
                runner.forget(id)
                browser?.forget(id)
                begin(listOf(id))
                conversations.deleteRows(id)
            }
        }
    }

    /**
     * Run-chat retention's delete (docs/design/scheduled-runs.md, "Run chats"): those of [ids] that are still task
     * [taskId]'s untouched run chats when their rows go (checked in the delete's own transaction), in one transaction,
     * with what [delete] cleans. The runner and the browser are asked to forget only the chats they hold anything of:
     * most old run chats have nothing there, and a thousand of them then cost no stops and main-thread hops. Forgotten
     * after the rows go, so a chat that turned out not to go is never stopped. Returns the chats deleted, helpers included.
     */
    suspend fun deleteRunChats(taskId: String, ids: List<String>): List<String> {
        if (ids.isEmpty()) return emptyList()
        return deleting { begin ->
            begin(ids)
            val gone = conversations.deleteRunChats(taskId, ids)
            for (id in gone) {
                if (runner.knows(id)) runner.forget(id)
                if (browser?.knows(id) == true) browser.forget(id)
            }
            gone
        }
    }

    /**
     * Runs [delete], which stops the chats' work, calls its argument with the chats, and then deletes their rows in one
     * transaction. The argument notes the chats and their helpers first ([ChatDeleteNotes]). However [delete] ends (a
     * failure or a cancel too), what is kept beside the chats that are gone goes after it; a chat still there keeps all.
     */
    suspend fun <T> deleting(external: Boolean = false, outputs: Set<String> = emptySet(), delete: suspend (begin: suspend (Collection<String>) -> Unit) -> T): T {
        var open: ChatDeleteNotes.Open? = null
        try {
            return delete { ids ->
                val chats = ids.flatMap { conversations.tree(it).ifEmpty { listOf(it) } }.distinct()
                val note = ChatDeleteNote(chats.associateWith { changes?.turnsOf(it).orEmpty() }, external, outputs)
                open = notes?.open(note) ?: ChatDeleteNotes.Open(note, "")
            }
        } finally {
            // The rows' delete has happened or it hasn't: a failure here is for the next start, not for the caller.
            withContext(NonCancellable) { open?.let { runCatching { finish(it) } } }
        }
    }

    /**
     * At start-up, off the main thread: finishes the deletes the last process didn't. Costs one look at an empty folder
     * when there are none. Returns how many there were.
     */
    suspend fun finishCutShort(): Int {
        val left = notes?.left().orEmpty()
        left.forEach { runCatchingCancellable { finish(it) } }
        return left.size
    }

    /** Clears what is kept beside [open]'s chats that are gone, and drops the note once nothing is left. */
    private suspend fun finish(open: ChatDeleteNotes.Open) {
        val note = open.note
        val gone = note.chats.keys - conversations.existing(note.chats.keys)
        if (gone.isEmpty() || forget(gone, note)) notes?.drop(open)
    }

    /** Each kind on its own, so one that fails doesn't keep the others; false when something is left to try again at the next start. */
    private suspend fun forget(gone: Set<String>, note: ChatDeleteNote): Boolean {
        val kinds = listOf<suspend () -> Boolean>(
            { conversations.forgetDeleted(gone, io) },
            { gone.forEach { appLock?.forgetChat(it) }; true },
            { withContext(io) { runner.forgetSaved(gone) } },
            { drafts?.forget(gone) != false },
            { quotes?.forget(gone) != false },
            { changes?.forgetDeleted(gone, note.chats.filterKeys(gone::contains).values.flatten()) != false },
            { external?.takeIf { note.external }?.saved?.forget(gone) != false },
            { deleteOutputs(note.outputs.takeIf { gone.size == note.chats.size }.orEmpty()) },
            { notices?.clear(gone); true },
            { shareCopies?.forget(gone) != false },
        )
        return kinds.map { kind -> runCatchingCancellable { kind() }.getOrDefault(false) }.all { it }
    }

    /** Saved long outputs (`.locus/out/<name>`), each only if it's a plain file of its own folder; false when one is still there. */
    private suspend fun deleteOutputs(names: Set<String>): Boolean {
        val root = workspace?.base ?: return true
        return withContext(io) {
            val dir = File(root, SavedOutput.DIR)
            if (names.isEmpty() || FileTrees.isLink(dir) || dir.parentFile?.let(FileTrees::isLink) != false) return@withContext true
            names.map { File(dir, it) }.filter { it.parentFile == dir && it.isFile && !FileTrees.isLink(it) }.map { it.delete() || !it.exists() }.all { it }
        }
    }
}
