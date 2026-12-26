package dev.locus.core.data.agent

import java.util.concurrent.ConcurrentHashMap

/** Files the user undid that a chat's agent hasn't been told about: put back ([undone]), or changed without going back whole ([incomplete]). */
data class UndoNote(val undone: List<String>, val incomplete: List<String> = emptyList()) {
    internal operator fun plus(later: UndoNote): UndoNote {
        // The latest undo of a path decides which it is.
        val now = later.undone.toSet() + later.incomplete
        return UndoNote((undone - now + later.undone).distinct(), (incomplete - now + later.incomplete).distinct())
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
}
