package dev.locus.feature.chat

import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.repository.DraftMoveRecord
import dev.locus.core.data.repository.QuoteDrafts
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.Conversation
import dev.locus.core.model.ImportedChats
import dev.locus.core.model.Part
import dev.locus.core.model.QuotedPassage

/** A chat the composer's draft can move to (docs/design/move-draft.md). A locked chat that's still closed is [redacted]: no title. */
internal data class DraftTarget(
    val id: String,
    val title: String,
    val redacted: Boolean,
    /** The chat's project's name, or null. */
    val project: String?,
    /** It has a draft of its own (text, or only quotes); the moved text goes after it. */
    val hasDraft: Boolean,
)

internal object DraftMoves {
    /** The most chats the sheet lists at once ([filter]); search reaches the rest. */
    const val MAX_TARGETS = 30

    /**
     * The chats a draft in [from] can move to, all of them, newest first: Locus chats only (not an agent's, whose
     * composer sends elsewhere, nor an imported archive, which takes no messages, nor a temporary chat), and not
     * [from] itself. A chat running a turn is offered: the draft waits in its box. A locked chat this session hasn't
     * opened is listed without its title, as home lists it ([AppLockStatus.redactInApp]). A chat in [drafts] has a draft:
     * its text, or "" when it holds only quotes ([draftTexts]).
     */
    fun targets(chats: List<Conversation>, from: String, lock: AppLockStatus?, projects: Map<String, String>, drafts: Map<String, String>): List<DraftTarget> =
        chats.asSequence()
            .filter { it.id != from && !it.external && !it.temporary && !it.hidden && !ImportedChats.isImported(it.id) }
            .sortedByDescending { it.updatedAt }
            .map { c ->
                val redacted = lock?.redactInApp(c.id) == true
                DraftTarget(
                    c.id,
                    title = if (redacted) "" else c.title,
                    redacted = redacted,
                    project = c.projectId?.let(projects::get),
                    hasDraft = drafts[c.id]?.let { it.isNotBlank() || it.isEmpty() } == true,
                )
            }
            .toList()

    /**
     * What the sheet lists for [query]: the newest [MAX_TARGETS] when it's blank, else those whose title or project
     * contains it (any case), newest first, [MAX_TARGETS] at most. A locked chat listed without its title matches
     * no query: what it's called isn't known here.
     */
    fun filter(targets: List<DraftTarget>, query: String): List<DraftTarget> {
        val q = query.trim()
        if (q.isEmpty()) return targets.take(MAX_TARGETS)
        return targets.asSequence()
            .filter { !it.redacted && (it.title.contains(q, ignoreCase = true) || it.project?.contains(q, ignoreCase = true) == true) }
            .take(MAX_TARGETS)
            .toList()
    }

    /** The target's own draft first, then the moved one: nothing the user typed there is lost. */
    fun merged(existing: String?, moved: String): String =
        existing?.takeIf { it.isNotBlank() }?.let { "${it.trimEnd()}\n\n$moved" } ?: moved

    /** Two arrivals' texts, one after the other, as [ChatDrafts.hand] joins them; a blank one adds nothing. */
    fun joined(first: String?, then: String): String = listOfNotNull(first?.takeIf { it.isNotBlank() }, then.takeIf { it.isNotBlank() }).joinToString(JOIN)

    /**
     * The target's box after Undo, from what it holds ([box]): its draft from [before] the move when it's just that
     * plus the [moved] text, else the box without the moved text and the blank line joining it, when it's still a whole
     * block there (where the move put it, after [before], else the last one), else the box as it is (the moved text
     * was edited, or typed straight on from). The moved text goes back to its chat either way, so at worst it's in both.
     */
    fun withoutMoved(box: String, before: String?, moved: String): String {
        val after = before?.takeIf { it.isNotBlank() }?.let { it.trimEnd() + JOIN }.orEmpty()
        val at = when {
            moved.isBlank() -> -1
            box.startsWith(after) && box.startsWith(moved, after.length) && isBlock(box, after.length, moved.length) -> after.length
            else -> lastBlock(box, moved)
        }
        return when {
            at < 0 -> box
            box == merged(before, moved) -> before.orEmpty()
            // A block after another goes with the blank line before it; the first one, with the one after it.
            at > 0 -> box.substring(0, at).removeSuffix(JOIN) + box.substring(at + moved.length)
            else -> box.substring(moved.length).removePrefix(JOIN)
        }
    }

    /** Where [moved] last stands in [box] as a whole block (the box's start or a blank line, then its end or one); -1 if nowhere. */
    private fun lastBlock(box: String, moved: String): Int {
        var at = box.lastIndexOf(moved)
        while (at >= 0 && !isBlock(box, at, moved.length)) at = if (at == 0) -1 else box.lastIndexOf(moved, at - 1)
        return at
    }

    private fun isBlock(box: String, at: Int, length: Int): Boolean {
        val end = at + length
        return (at == 0 || (at >= JOIN.length && box.startsWith(JOIN, at - JOIN.length))) && (end == box.length || box.startsWith(JOIN, end))
    }

    /** What [merged] puts between two drafts. */
    private const val JOIN = "\n\n"
}

/**
 * "Move draft to…" (docs/design/move-draft.md): the chats it can go to (null while they load), and moving it to one
 * (null: a new chat). [appLock] asks for the phone's lock before the draft moves into a locked chat listed unnamed.
 */
@androidx.compose.runtime.Stable
internal class DraftMoveActions(val targets: Flow<List<DraftTarget>?>, val appLock: AppLock? = null, val move: (to: String?) -> Unit)

/** What a chat's composer has to do after a draft moved (docs/design/move-draft.md). */
internal sealed interface DraftEvent {
    /** This chat's draft, [text], is now chat [to]'s: empty the box if it still holds it, and open that chat. */
    data class MovedAway(val to: String, val text: String) : DraftEvent

    /** Another chat's draft, [text], was moved here: it goes after what the box holds. */
    data class Arrived(val text: String) : DraftEvent

    /** Undo took a moved draft back out of this chat: the box now holds [text], and chat [back] (where it came from) opens. */
    data class Replaced(val text: String, val back: String) : DraftEvent
}

/** The chat a draft was to move to was deleted (or can't take one) meanwhile. */
internal class DraftTargetGone : IllegalStateException("That chat is gone.")

/**
 * Moves a composer's draft, text and attachments, to another chat or a new one (docs/design/move-draft.md). [chats]
 * reads a chat, [create] makes one in a project (or none) and [delete] removes it again, [place] makes an attachment
 * fit the target's folder (a project chat's tools are rooted in the project). Everything is ready before anything
 * changes: a failure throws and leaves both chats as they were (a chat made for it is deleted). Clearing the source
 * is the caller's, once this returns. Quotes ([QuoteDrafts], docs/design/quote-reply.md) move with the draft and
 * join after the target's own.
 */
internal class DraftMover(
    private val drafts: ChatDrafts,
    private val chats: suspend (String) -> Conversation?,
    private val create: suspend (projectId: String?) -> Conversation,
    private val delete: suspend (String) -> Unit,
    private val place: suspend (Part.Attachment, Conversation) -> Part.Attachment,
    private val quoteDrafts: QuoteDrafts? = null,
) {
    /** Returns the target chat's id. The move is kept for Undo ([ChatDrafts.moves]) once the target holds it. */
    suspend fun move(from: String, text: String, attachments: List<Part.Attachment>, to: String?, quotes: List<QuotedPassage> = emptyList()): String {
        require(to != from) { "A draft can't move to its own chat." }
        val source = chats(from)
        val target = if (to == null) {
            create(source?.takeUnless { it.temporary }?.projectId)
        } else {
            chats(to)?.takeIf { !it.external && !it.temporary && !ImportedChats.isImported(it.id) } ?: throw DraftTargetGone()
        }
        var files: List<Part.Attachment>? = null
        try {
            files = attachments.map { place(it, target) }
        } finally {
            // A file that couldn't be placed: the chat made for it goes again, even when the move was cancelled.
            if (files == null && to == null) withContext(NonCancellable) { delete(target.id) }
        }
        // The target's draft is written (memory now, disk queued) before the caller clears the source's, on
        // the same writer, so a process killed in between leaves the draft in both chats, never in neither.
        val before = drafts.get(target.id)
        if (text.isNotBlank()) drafts.set(target.id, DraftMoves.merged(before, text))
        // The same for the quotes, on their own writer: after the target's, before the caller clears the source's.
        if (quotes.isNotEmpty()) quoteDrafts?.update(target.id) { own -> own + quotes.filter { q -> own.none { it.id == q.id } } }
        drafts.moves.record(
            DraftMoveRecord(
                from, target.id, text, files.orEmpty(), attachments, before, createdChat = to == null, fromTemporary = source?.temporary == true,
                quotes = quotes.takeIf { quoteDrafts != null }.orEmpty(),
            ),
        )
        // A composer already open on the target adds it to what it shows; one opened later reads the draft.
        drafts.hand(target.id, text, files.orEmpty(), quotes = quotes.isNotEmpty() && quoteDrafts != null)
        return target.id
    }
}
