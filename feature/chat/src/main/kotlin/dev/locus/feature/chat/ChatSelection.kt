package dev.locus.feature.chat

import androidx.compose.runtime.saveable.Saver

/*
 * Selecting several chats in All chats (docs/design/chat-selection.md): what is selected, what the actions on the
 * selection will do, and which chats an export may include. Pure, so the rules are tested without a screen.
 */

/** [ids] with [id] added, or taken out when it's already in. */
internal fun Set<String>.toggled(id: String): Set<String> = if (id in this) this - id else this + id

/**
 * The selection kept to the chats [shown] now: a chat deleted elsewhere, filtered out or no longer matching the
 * search leaves it, so no action ever reaches a chat the user can't see selected.
 */
internal fun Set<String>.within(shown: List<ConversationRow>): Set<String> {
    if (isEmpty()) return this
    val ids = shown.mapTo(HashSet()) { it.conversation.id }
    return filterTo(LinkedHashSet()) { it in ids }
}

/** "Select all": every chat [shown] added to the selection. */
internal fun Set<String>.withAll(shown: List<ConversationRow>): Set<String> = this + shown.map { it.conversation.id }

/** The selected chats among [rows], in the list's order. */
internal fun List<ConversationRow>.selectedOf(ids: Set<String>): List<ConversationRow> = filter { it.conversation.id in ids }

/** Pin, unless every selected chat is pinned already: then Unpin (as Gmail's star does for a mixed selection). */
internal fun List<ConversationRow>.pinsAll(): Boolean = any { !it.conversation.pinned }

/** What deleting a selection has to say before it happens. */
internal data class DeletePlan(
    val ids: List<String>,
    /** Chats running or waiting for an approval: deleting stops them first. */
    val working: Int,
    /** Coding-agent chats: deleting closes their agent's session. */
    val agents: Int,
    /** Locked chats this session hasn't unlocked: the device unlock comes first. */
    val locked: Int = 0,
) {
    /** Working chats keep the confirm sheet and an immediate delete; any other delete is undoable instead. */
    val needsConfirm: Boolean get() = working > 0

    /** A locked chat's delete (as its export) asks for the screen lock first. */
    val needsUnlock: Boolean get() = locked > 0
}

internal fun deletePlan(rows: List<ConversationRow>): DeletePlan = DeletePlan(
    ids = rows.map { it.conversation.id },
    working = rows.count { it.running || it.needsApproval },
    agents = rows.count { it.agent != null },
    locked = rows.count { it.redacted },
)

/**
 * What an export of a selection includes: locked chats this session hasn't unlocked stay out ([lockedOut]), because
 * an export is their content in a file anyone can then read (docs/design/app-lock.md).
 */
internal data class ExportPlan(val ids: List<String>, val lockedOut: Int)

internal fun exportPlan(rows: List<ConversationRow>): ExportPlan {
    val (hidden, open) = rows.partition { it.redacted }
    return ExportPlan(open.map { it.conversation.id }, hidden.size)
}

/** One chat ready to export: what [ChatExport] needs. */
internal data class ChatToExport(val title: String, val startedAt: Long, val items: List<ChatItem>, val replier: String? = null, val id: String = "")

/** The selection across rotation and process death, as a list (a Bundle has no sets of strings). */
internal val SelectionSaver: Saver<Set<String>, ArrayList<String>> = Saver(save = { ArrayList(it) }, restore = { it.toSet() })

/** [names] made distinct for one export ("Notes.md", "Notes (2).md"), so two chats never write one file. Pure. */
internal fun distinctNames(names: List<String>): List<String> {
    val taken = HashSet<String>()
    return names.map { name ->
        val stem = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var candidate = name
        var n = 2
        while (!taken.add(candidate.lowercase())) candidate = "$stem (${n++})$extension"
        candidate
    }
}

/** What All chats' selection bar does (docs/design/chat-selection.md). */
internal class SelectionActions(
    val close: () -> Unit,
    val selectAll: () -> Unit,
    val pin: () -> Unit,
    val export: () -> Unit,
    val delete: () -> Unit,
)
