package dev.locus.feature.chat

import dev.locus.core.data.repository.ChatDrafts
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.Conversation
import dev.locus.core.model.ImportedChats
import dev.locus.core.model.Part

/** A chat the composer's draft can move to (docs/design/move-draft.md). A locked chat that's still closed is [redacted]: no title. */
internal data class DraftTarget(
    val id: String,
    val title: String,
    val redacted: Boolean,
    /** The chat's project's name, or null. */
    val project: String?,
    /** It has a draft of its own; the moved text goes after it. */
    val hasDraft: Boolean,
)

internal object DraftMoves {
    /** The most chats offered; the rest are older than anyone moves a draft to. */
    const val MAX_TARGETS = 30

    /**
     * The chats a draft in [from] can move to, newest first: Locus chats only (not an agent's, whose composer
     * sends elsewhere, nor an imported archive, which takes no messages), and not [from] itself. A locked chat
     * this session hasn't opened is listed without its title, as home lists it ([AppLockStatus.redactInApp]).
     */
    fun targets(chats: List<Conversation>, from: String, lock: AppLockStatus?, projects: Map<String, String>, drafts: Map<String, String>): List<DraftTarget> =
        chats.asSequence()
            .filter { it.id != from && !it.external && !it.temporary && !it.hidden && !ImportedChats.isImported(it.id) }
            .sortedByDescending { it.updatedAt }
            .take(MAX_TARGETS)
            .map { c ->
                val redacted = lock?.redactInApp(c.id) == true
                DraftTarget(
                    c.id,
                    title = if (redacted) "" else c.title,
                    redacted = redacted,
                    project = c.projectId?.let(projects::get),
                    hasDraft = !drafts[c.id].isNullOrBlank(),
                )
            }
            .toList()

    /** The target's own draft first, then the moved one: nothing the user typed there is lost. */
    fun merged(existing: String?, moved: String): String =
        existing?.takeIf { it.isNotBlank() }?.let { "${it.trimEnd()}\n\n$moved" } ?: moved
}

/** "Move draft to…" (docs/design/move-draft.md): the chats it can go to (null while they load), and moving it to one (null: a new chat). */
@androidx.compose.runtime.Stable
internal class DraftMoveActions(val targets: Flow<List<DraftTarget>?>, val move: (to: String?) -> Unit)

/** What a chat's composer has to do after a draft moved (docs/design/move-draft.md). */
internal sealed interface DraftEvent {
    /** This chat's draft, [text], is now chat [to]'s: empty the box if it still holds it, and open that chat. */
    data class MovedAway(val to: String, val text: String) : DraftEvent

    /** Another chat's draft, [text], was moved here: it goes after what the box holds. */
    data class Arrived(val text: String) : DraftEvent
}

/** The chat a draft was to move to was deleted (or can't take one) meanwhile. */
internal class DraftTargetGone : IllegalStateException("That chat is gone.")

/**
 * Moves a composer's draft, text and attachments, to another chat or a new one (docs/design/move-draft.md). [chats]
 * reads a chat, [create] makes one in a project (or none) and [delete] removes it again, [place] makes an attachment
 * fit the target's folder (a project chat's tools are rooted in the project). Everything is ready before anything
 * changes: a failure throws and leaves both chats as they were (a chat made for it is deleted). Clearing the source
 * is the caller's, once this returns.
 */
internal class DraftMover(
    private val drafts: ChatDrafts,
    private val chats: suspend (String) -> Conversation?,
    private val create: suspend (projectId: String?) -> Conversation,
    private val delete: suspend (String) -> Unit,
    private val place: suspend (Part.Attachment, Conversation) -> Part.Attachment,
) {
    /** Returns the target chat's id. */
    suspend fun move(from: String, text: String, attachments: List<Part.Attachment>, to: String?): String {
        require(to != from) { "A draft can't move to its own chat." }
        val target = if (to == null) {
            create(chats(from)?.takeUnless { it.temporary }?.projectId)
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
        if (text.isNotBlank()) drafts.set(target.id, DraftMoves.merged(drafts.get(target.id), text))
        // A composer already open on the target adds it to what it shows; one opened later reads the draft.
        drafts.hand(target.id, text, files.orEmpty())
        return target.id
    }
}
