package dev.locus.core.data.search

import dev.locus.core.database.MessageHitRow
import dev.locus.core.model.Conversation
import dev.locus.core.model.Role

/** A chat found by a search: its newest matching message, or only its title. */
data class ChatSearchHit(
    val conversation: Conversation,
    /** Null when only the title matched. */
    val message: MessageMatch? = null,
) {
    /** When the match happened: the message's time, or the chat's last activity for a title match. */
    val at: Long get() = message?.createdAt ?: conversation.updatedAt
}

data class MessageMatch(
    val id: String,
    val role: Role,
    val createdAt: Long,
    val snippet: Highlighted,
    /** False when the message is on a branch the chat isn't showing (an earlier version of a reply or edit). */
    val onShownBranch: Boolean,
    /** The user ran a blocked call themselves, and the match is the agent's line about it (`RanAnyway.lineOf`), not the user's words. */
    val ranAnyway: Boolean = false,
)

/** Where [ChatSearch] reads from; the database in the app, lists in tests. */
internal interface SearchSource {
    /** The user's chats (helper chats left out). */
    suspend fun chats(): List<Conversation>

    /** See `MessageDao.search`. */
    suspend fun messages(match: String, tokens: Int, limit: Int, skip: Collection<String>): List<MessageHitRow>

    /** Ids of the messages on the branch the chat shows. */
    suspend fun shownBranch(conversationId: String): Set<String>

    /** Whether message [id] is a call the user ran anyway ([MessageMatch.ranAnyway]). */
    suspend fun isRanAnyway(id: String): Boolean
}

/**
 * Full-text search over the user's chats: one result per chat, newest match first. Message text comes
 * from the FTS5 index (every branch; see docs/design/search.md), titles are matched here.
 */
internal class ChatSearch(private val source: SearchSource) {
    /** With [projectId], only that project's chats are found, and the limit counts only them. The messages [skip] aren't looked at. */
    suspend fun search(
        raw: String,
        limit: Int = DEFAULT_LIMIT,
        snippetTokens: Int = SNIPPET_TOKENS,
        projectId: String? = null,
        skip: Collection<String> = emptyList(),
    ): List<ChatSearchHit> {
        val query = SearchQuery.parse(raw)
        if (query.isEmpty) return emptyList()
        val chats = source.chats().filter { projectId == null || it.projectId == projectId }.associateBy { it.id }
        // The index knows no projects: it gives every chat's match, and the project's newest are kept.
        val rows = query.match?.let { source.messages(it, snippetTokens.coerceIn(1, 64), if (projectId == null) limit else Int.MAX_VALUE, skip) }.orEmpty()
        val byMessage = rows.mapNotNull { row -> chats[row.conversationId]?.let { it to row } }.take(limit).map { (chat, row) ->
            val role = runCatching { Role.valueOf(row.role) }.getOrDefault(Role.USER)
            ChatSearchHit(
                chat,
                MessageMatch(
                    id = row.messageId,
                    role = role,
                    createdAt = row.createdAt,
                    snippet = SearchSnippet.parse(row.snippet),
                    onShownBranch = row.messageId in source.shownBranch(row.conversationId),
                    ranAnyway = role == Role.USER && source.isRanAnyway(row.messageId),
                ),
            )
        }
        val found = byMessage.mapTo(HashSet()) { it.conversation.id }
        val byTitle = chats.values.filter { it.id !in found && query.matchesTitle(it.title) }.map { ChatSearchHit(it) }
        return (byMessage + byTitle).sortedByDescending { it.at }.take(limit)
    }

    companion object {
        const val DEFAULT_LIMIT = 50

        /** About two lines on a phone. */
        const val SNIPPET_TOKENS = 18
    }
}
