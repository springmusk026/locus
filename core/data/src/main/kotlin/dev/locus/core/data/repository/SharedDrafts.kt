package dev.locus.core.data.repository

import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.model.ModeNote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What another app put into a chat's draft (the share sheet, or "Ask in a new chat" on selected text: app
 * `ShareViewModel`), until the user sends it or drops the draft (#709, docs/design/android-bridge.md):
 * - The next message sent in that chat carries [ModeNote.shared] ([sendNote]), so the run is tainted and the hosts
 *   in it don't count as named by the user, whatever the user changed in it. Files alone mark it too: their names
 *   and the draft's paths came from that app.
 * - Shared files, copied into `inbox/` when the share arrived: a sent message that names one keeps it. When the chat
 *   is left with an empty draft ([left]), each copy that no chat's draft names is deleted.
 *
 * "Move draft to…" and its Undo take the entry along ([moved]). In memory only: after Locus is stopped, such a draft
 * is plain text again and its files stay, as they did before, except for a share or selection whose waiting intent
 * is replayed after the restart: app `ShareViewModel` marks that chat again, without its files (#745).
 */
@Singleton
class SharedDrafts(private val scope: CoroutineScope, private val delete: suspend (path: String) -> Unit) {
    @Inject constructor(@ApplicationScope scope: CoroutineScope, workspace: Workspace) :
        this(scope, { path -> withContext(Dispatchers.IO) { workspace.resolveStored(path).delete() } })

    private class Share(val files: Set<String>)

    private val shares = ConcurrentHashMap<String, Share>()

    /** Copies of a share whose message was sent without them: deleted when the draft goes, but no longer a mark. */
    private val pending = ConcurrentHashMap<String, Set<String>>()

    /** Another app's share or selection opened [chatId]'s draft, with [files] (workspace paths) copied for it. */
    fun shared(chatId: String, files: List<String> = emptyList()) {
        shares.merge(chatId, Share(files.toSet())) { old, new -> Share(old.files + new.files) }
    }

    /** Whether [chatId]'s draft is another app's words now: the next message sent there gets [sendNote]'s note. */
    fun holds(chatId: String): Boolean = shares.containsKey(chatId)

    /**
     * [from]'s draft moved to [to] ("Move draft to…", or its Undo): the mark and the copies go with it. With [keep]
     * (an Undo, when [from] may also hold its own share that came before the move) [from] keeps its mark too: both
     * chats count as marked rather than one losing it.
     */
    fun moved(from: String, to: String, keep: Boolean = false) {
        val share = if (keep) shares[from] else shares.remove(from)
        share?.let { shares.merge(to, it) { old, new -> Share(old.files + new.files) } }
        val files = if (keep) pending[from] else pending.remove(from)
        files?.let { pending.merge(to, it) { old, new -> old + new } }
    }

    /**
     * [text] is being sent in [chatId]: the note it carries when the draft came from a share (null when none). The
     * shared files it names are the message's from now on, and are never deleted.
     */
    fun sendNote(chatId: String, text: String): String? {
        pending.computeIfPresent(chatId) { _, files -> files.filterNot { it in text }.toSet().ifEmpty { null } }
        val share = shares.remove(chatId) ?: return null
        val unsent = share.files.filterNot { it in text }.toSet()
        // The rest of the files wait for the draft to go; they no longer mark a message the user writes next.
        if (unsent.isNotEmpty()) pending[chatId] = unsent
        return ModeNote.shared()
    }

    /**
     * The user left [chatId] with [draft] in its composer; [drafts] is every chat's saved draft. With an empty draft
     * the share is over: its copies no draft names are deleted (one moved to another chat's draft stays there).
     */
    fun left(chatId: String, draft: String?, drafts: Collection<String>) {
        if (!draft.isNullOrBlank()) return
        val files = shares.remove(chatId)?.files.orEmpty() + pending.remove(chatId).orEmpty()
        val dropped = files.filter { path -> drafts.none { path in it } }
        if (dropped.isNotEmpty()) scope.launch { dropped.forEach { runCatching { delete(it) } } }
    }
}
