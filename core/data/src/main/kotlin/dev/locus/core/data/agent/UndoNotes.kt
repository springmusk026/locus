package dev.locus.core.data.agent

import dev.locus.core.model.ModeNote
import java.util.concurrent.ConcurrentHashMap

/** Files the user undid that a chat's agent hasn't been told about: put back ([undone]), or changed without going back whole ([incomplete]). */
data class UndoNote(val undone: List<String>, val incomplete: List<String> = emptyList()) {
    internal operator fun plus(later: UndoNote): UndoNote {
        // The latest undo of a path decides which it is.
        val now = later.undone.toSet() + later.incomplete
        return UndoNote((undone - now + later.undone).distinct(), (incomplete - now + later.incomplete).distinct())
    }

    /** What a coding agent is told of it, before the user's message. */
    fun forAgent(): String {
        val back = undone.takeIf { it.isNotEmpty() }?.let { "the user undid your changes to ${it.joinToString(", ")}. Read those files again before you change them." }
        val cut = incomplete.takeIf { it.isNotEmpty() }?.let { ModeNote.incompleteUndo(it) }
        return "[Locus: ${listOfNotNull(back, cut).joinToString(" ")}]"
    }
}

/**
 * [UndoNote]s by chat until its agent's next message, for Locus's chats ([ChatRewind]) and coding agents' chats
 * alike. They outlive the chat's screen, and are kept in memory only.
 */
class UndoNotes {
    private val byChat = ConcurrentHashMap<String, UndoNote>()

    fun add(conversationId: String, note: UndoNote) {
        if (note.undone.isEmpty() && note.incomplete.isEmpty()) return
        byChat.merge(conversationId, note) { old, new -> old + new }
    }

    /** The chat's note, once. */
    fun take(conversationId: String): UndoNote? = byChat.remove(conversationId)

    /**
     * Sends a coding agent something with [send], given the chat's note as its words ([UndoNote.forAgent]) or null. The
     * note is used up once [reached] says the agent has it; when [send] throws, or it didn't reach the agent, it's kept
     * for the next message, before what was undone meanwhile.
     */
    suspend fun <T> telling(conversationId: String, reached: (Result<T>) -> Boolean = { it.isSuccess }, send: suspend (note: String?) -> T): T {
        val note = take(conversationId) ?: return send(null)
        // A cancelled send too: it's rethrown below, and the note is kept.
        val result = runCatching { send(note.forAgent()) }
        if (!reached(result)) byChat.merge(conversationId, note) { later, old -> old + later }
        return result.getOrThrow()
    }
}
