package dev.locus.feature.chat

import dev.locus.core.agent.QuotedReplies
import dev.locus.core.data.repository.QuoteDrafts
import dev.locus.core.model.QuoteOrigin
import dev.locus.core.model.QuotedPassage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

/** What quoting did, for the chat to say ([QuoteHandler]). */
internal enum class QuoteAdd {
    ADDED,

    /** Added, shortened to its start and end ([QuotedReplies.MAX_CHARS]). */
    SHORTENED,

    /** Not added: the composer already holds [QuotedReplies.MAX_QUOTES]. */
    FULL,

    /** Not added: nothing to quote (only spaces or hidden characters). */
    EMPTY,
}

/**
 * The passages a chat's composer has quoted and not sent (docs/design/quote-reply.md), kept in [store] as part of the
 * chat's draft, so they outlive a rotation, leaving the chat and the process. [origin] reads what the chat has read,
 * for a quote taken now. Shared by a Locus chat's view model and a coding agent's.
 */
internal class PendingQuotes(
    private val chatId: String,
    private val store: QuoteDrafts,
    private val scope: CoroutineScope,
    private val origin: suspend () -> QuoteOrigin,
) {
    /** Kept in memory only: a temporary chat, and any chat until it's known not to be one ([onDisk]). */
    @Volatile var inMemory: Boolean = true
        private set

    /** The quotes waiting, oldest first. */
    val quotes: StateFlow<List<QuotedPassage>> = store.quotes.map { it[chatId].orEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, store.get(chatId))

    /** The quotes waiting now, as stored (not behind [quotes]). */
    fun current(): List<QuotedPassage> = store.get(chatId)

    /** What the model would read for the quotes waiting now ([QuotedReplies.forModel]), for a size estimate; "" for none. */
    val modelText: String get() = QuotedReplies.forModel(current()).orEmpty()

    /** Known now: [on] writes them to disk from here on (what was quoted meanwhile too); false keeps them in memory. */
    fun onDisk(on: Boolean) {
        inMemory = !on
        if (on && current().isNotEmpty()) store.set(chatId, current())
    }

    /**
     * Quotes [text] (a selection, or a whole reply's Markdown): cleaned and shortened as [QuotedReplies.passage] does.
     * It's added at once as outside content, the strongest, so a Send tapped straight after takes it; what the chat had
     * read is put right once it's looked up, if it's still waiting. Says what happened; nothing is added when it's full.
     */
    fun add(text: String): QuoteAdd {
        val passage = QuotedReplies.passage(text, QuoteOrigin.OUTSIDE)
        return if (passage == null) QuoteAdd.EMPTY else add(passage)
    }

    private fun add(passage: QuotedPassage): QuoteAdd {
        var added = false
        store.update(chatId, inMemory) { list ->
            added = list.size < QuotedReplies.MAX_QUOTES
            if (added) list + passage else list
        }
        if (!added) return QuoteAdd.FULL
        scope.launch {
            val read = origin()
            if (read != passage.origin && current().any { it.id == passage.id }) {
                store.update(chatId, inMemory) { list -> list.map { if (it.id == passage.id) it.copy(origin = read) else it } }
            }
        }
        return if (passage.omittedChars > 0) QuoteAdd.SHORTENED else QuoteAdd.ADDED
    }

    /** Takes quote [id] off the composer. */
    fun remove(id: String) {
        store.update(chatId, inMemory) { list -> list.filterNot { it.id == id } }
    }

    /** The user's [comment] on quote [id] alone. */
    fun setComment(id: String, comment: String) {
        store.update(chatId, inMemory) { list -> list.map { if (it.id == id) it.copy(comment = comment.trim()) else it } }
    }

    /**
     * Puts a rewound or stopped message's [list] back, each with an id of its own: before what waits, since the message's words number
     * its quotes from 1 (#865). Says how many of the waiting ones no longer fit in [most] and were dropped, the newest first.
     */
    fun putBack(list: List<QuotedPassage>, most: Int = QuotedReplies.MAX_QUOTES): Int {
        if (list.isEmpty()) return 0
        var dropped = 0
        store.update(chatId, inMemory) { now ->
            val all = list.map { it.copy(id = UUID.randomUUID().toString()) } + now
            dropped = (all.size - most).coerceAtLeast(0)
            all.dropLast(dropped)
        }
        return dropped
    }

    /** [sent] went with a message: they leave the composer; one quoted meanwhile stays. */
    fun sent(sent: List<QuotedPassage>) {
        if (sent.isEmpty()) return
        val ids = sent.mapTo(HashSet()) { it.id }
        store.update(chatId, inMemory) { list -> list.filterNot { it.id in ids } }
    }

    /**
     * The quotes that [moved] to this chat with a draft, as they are here now (a comment changed here stays), or as they
     * moved when one was removed meanwhile: what Undo takes back, so they're never in neither chat.
     */
    fun movedBack(moved: List<QuotedPassage>): List<QuotedPassage> {
        val here = current().associateBy { it.id }
        return moved.map { here[it.id] ?: it }
    }

    /** Hands every quote waiting to chat [to] (a new chat the draft went to), after its own, then lets them go here. */
    fun moveTo(to: String) {
        val quotes = current()
        if (quotes.isEmpty()) return
        store.update(to) { own -> own + quotes.filter { q -> own.none { it.id == q.id } } }
        sent(quotes)
    }

    /** Drops every quote (a temporary chat left). */
    fun clear() = store.set(chatId, emptyList(), inMemory = inMemory)
}
