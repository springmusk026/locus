package dev.locus.core.data.repository

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.model.Part
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the user typed in each chat's composer and hasn't sent, kept when they leave the chat and across
 * restarts, and shown as "Draft:" in the chat list (#319). One small text file per chat in no-backup storage,
 * as [dev.locus.core.data.agent.MessageQueue] keeps queued messages: no database change, and a restored
 * backup never brings back a stale draft. A temporary chat's draft stays in memory only.
 *
 * [dir] null keeps every draft in memory (tests).
 */
@Singleton
class ChatDrafts(
    private val dir: File?,
    private val writer: Executor = Executor { it.run() },
) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        File(context.noBackupFilesDir, DIR),
        Executors.newSingleThreadExecutor { r -> Thread(r, "locus-drafts").apply { isDaemon = true } }::execute,
    )

    private val _drafts = MutableStateFlow<Map<String, String>>(emptyMap())
    private val loaded = lazy { load() }

    /** Every chat's unsent text, by chat id. */
    val drafts: StateFlow<Map<String, String>>
        get() {
            loaded.value
            return _drafts.asStateFlow()
        }

    /** The unsent text of [chatId], or null. */
    fun get(chatId: String): String? {
        loaded.value
        return _drafts.value[chatId]
    }

    /** Keeps [text] as [chatId]'s draft (on disk unless [inMemory]); blank text drops it. */
    fun set(chatId: String, text: String, inMemory: Boolean = false) {
        loaded.value
        val kept = text.takeIf { it.isNotBlank() }
        if (inMemory && _drafts.value[chatId] == kept) return
        _drafts.update { if (kept == null) it - chatId else it + (chatId to kept) }
        // In memory only: nothing on disk (a temporary chat), or the write comes once typing pauses.
        if (!inMemory) write(chatId, kept)
    }

    /**
     * Adds [text] after [chatId]'s draft, never over it, also when the chat is open: its composer is handed it ([hand]).
     * For words that couldn't be sent (a reply from a notification), so no Undo is offered. [inMemory] as in [set].
     */
    fun add(chatId: String, text: String, inMemory: Boolean = false) {
        if (text.isBlank()) return
        loaded.value
        var whole = text
        _drafts.update { all ->
            whole = joinedDraft(all[chatId], text)
            all + (chatId to whole)
        }
        if (!inMemory) write(chatId, whole)
        hand(chatId, text, emptyList(), moved = false)
    }

    private val arrived = MutableStateFlow<Map<String, DraftArrival>>(emptyMap())

    /**
     * Hands [chatId]'s composer what was just moved to it from another chat's draft ("Move draft to…"), after the
     * text was added to its saved draft. A composer open on that chat adds both to what it shows; one opened later
     * reads the text from the saved draft and takes only the attachments. In memory only, as a composer's unsent
     * attachments always are: the files are in the workspace, only the composer's list of them is here.
     * [undone] is set when this hands a move back to the chat it came from (Undo): that arrival offers no Undo itself.
     * One joined with a real move's is a move again (Undo is offered for that one), so [undone] stays only while every
     * arrival joined is a hand-back. [discard] names a chat made for the undone move, to delete once this chat shows
     * the draft again; it's kept through joins. [quotes]: the move also carried quotes ([QuoteDrafts] holds them), so it
     * arrives (and offers Undo) even with no text or files. [moved] false: nothing was moved ([add]), so there's no Undo.
     */
    fun hand(
        chatId: String,
        text: String,
        attachments: List<Part.Attachment>,
        undone: DraftMoveRecord? = null,
        discard: List<String> = emptyList(),
        quotes: Boolean = false,
        moved: Boolean = true,
    ) {
        if (text.isBlank() && attachments.isEmpty() && !quotes) return
        arrived.update { all ->
            val before = all[chatId]
            val joined = listOfNotNull(before?.text?.takeIf { it.isNotBlank() }, text.takeIf { it.isNotBlank() }).joinToString("\n\n")
            val handBack = undone?.takeIf { before == null || before.undone != null }
            all + (chatId to DraftArrival(joined, before?.attachments.orEmpty() + attachments, handBack, before?.discard.orEmpty() + discard, moved || before?.moved == true))
        }
    }

    /** The last draft moved into each chat, while its Undo may still be offered (docs/design/move-draft.md). */
    val moves = DraftMoveRecords()

    /** What was handed to [chatId] and not taken yet, as it arrives. */
    fun arrivals(chatId: String): Flow<DraftArrival?> = arrived.map { it[chatId] }.distinctUntilChanged()

    /** What was handed to [chatId], once: it's that chat's composer's from then on. */
    fun take(chatId: String): DraftArrival? = arrived.getAndUpdate { it - chatId }[chatId]

    /** Drops [chatId]'s draft (the chat was deleted). */
    fun clear(chatId: String) {
        loaded.value
        _drafts.update { it - chatId }
        write(chatId, null)
    }

    /** [clear] for deleted chats [chatIds], returning once their files are gone; false when one still is there. */
    suspend fun forget(chatIds: Collection<String>): Boolean {
        loaded.value
        _drafts.update { it - chatIds.toSet() }
        val dir = dir ?: return true
        return deletedOn(writer::execute) { chatIds.filter(SAFE_ID::matches).map { dir.deleteSaved(it, SUFFIX) }.all { it } }
    }

    private fun load() {
        val files = dir?.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }.orEmpty()
        val saved = files.mapNotNull { f -> runCatching { f.name.removeSuffix(SUFFIX) to f.readText() }.getOrNull()?.takeIf { it.second.isNotBlank() } }.toMap()
        // Anything set before the files were read wins.
        _drafts.update { saved + it }
    }

    private fun write(chatId: String, text: String?) {
        val dir = dir ?: return
        // Chat ids are UUIDs; anything else never becomes a path.
        if (!SAFE_ID.matches(chatId)) return
        writer.execute {
            runCatching {
                val file = File(dir, chatId + SUFFIX)
                if (text == null) {
                    file.delete()
                    return@runCatching
                }
                dir.mkdirs()
                val tmp = File(dir, "$chatId$SUFFIX.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file)) {
                    file.delete()
                    tmp.renameTo(file)
                }
            }
        }
    }

    companion object {
        const val DIR = "drafts"
        private const val SUFFIX = ".txt"
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,100}")
    }
}

/**
 * A draft moved to a chat from another ([ChatDrafts.hand]): the text added to its draft, and the attached files.
 * [undone] is the move this hands back (Undo), or null when it is, or includes, a move. [discard]: chats made for
 * undone moves, deleted once this chat shows the draft again if they're still empty. [moved]: a draft moved is part of
 * it; false for words only given back ([ChatDrafts.add]).
 */
data class DraftArrival(
    val text: String,
    val attachments: List<Part.Attachment>,
    val undone: DraftMoveRecord? = null,
    val discard: List<String> = emptyList(),
    val moved: Boolean = true,
)

/** [existing] with [added] after it, a blank line between them: nothing typed in the box is lost. */
fun joinedDraft(existing: String?, added: String): String =
    existing?.takeIf { it.isNotBlank() }?.let { it.trimEnd() + DRAFT_JOIN + added } ?: added

/**
 * What was added to the draft ([ChatDrafts.add], maybe before Locus was closed) since a composer held [box], which Android
 * restores as it was last seen: the rest of [saved] after it; null when nothing was.
 */
fun addedToDraft(box: String, saved: String): String? =
    if (box.isBlank()) saved.takeIf { it.isNotBlank() } else saved.removePrefix(box.trimEnd() + DRAFT_JOIN).takeIf { it != saved && it.isNotBlank() }

private const val DRAFT_JOIN = "\n\n"

/**
 * A draft moved from chat [from] into chat [to] ("Move draft to…", docs/design/move-draft.md), kept so Undo can put
 * it back: the moved [text], the files as [placed] in the target (a copy in its project's inbox, or the same file)
 * and as they were in the source ([originals]), the target's draft before it arrived ([targetBefore]), whether
 * [to] was made for the move ([createdChat]), whether [from] is a temporary chat, whose draft stays in memory
 * ([fromTemporary]), and the quotes that moved with it ([quotes], docs/design/quote-reply.md), which Undo takes back.
 */
data class DraftMoveRecord(
    val from: String,
    val to: String,
    val text: String,
    val placed: List<Part.Attachment>,
    val originals: List<Part.Attachment>,
    val targetBefore: String?,
    val createdChat: Boolean,
    val fromTemporary: Boolean = false,
    val quotes: List<dev.locus.core.model.QuotedPassage> = emptyList(),
)

/** The last move into each chat ([DraftMoveRecord]), in memory only: Undo is offered only while its message shows. */
class DraftMoveRecords {
    private val records = MutableStateFlow<Map<String, DraftMoveRecord>>(emptyMap())

    /** Keeps [move] as the last one into its target, in place of any before it. */
    fun record(move: DraftMoveRecord) = records.update { it + (move.to to move) }

    /** The last move into chat [to] that can still be undone, or null. */
    fun undoRecord(to: String): DraftMoveRecord? = records.value[to]

    /**
     * Forgets the last move into chat [to] (only if it's still [move], when given) and returns it: null when there
     * was none, so taking it for an Undo happens once.
     */
    fun clearRecord(to: String, move: DraftMoveRecord? = null): DraftMoveRecord? {
        var taken: DraftMoveRecord? = null
        records.update { all ->
            val current = all[to]
            if (current == null || (move != null && current != move)) {
                taken = null
                all
            } else {
                taken = current
                all - to
            }
        }
        return taken
    }
}
