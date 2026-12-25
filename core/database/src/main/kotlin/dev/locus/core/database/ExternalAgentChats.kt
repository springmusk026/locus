package dev.locus.core.database

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * An external-agent chat (v22, docs/design/external-agents.md): a chat with a coding agent Locus drives
 * over the Agent Client Protocol. Its `conversations` row is hidden (kept out of everything the model reads:
 * history, chat_history and the recent-chats block of Locus's own prompt; the user's lists add it back with
 * [ConversationDao.observeListed]) and holds the title and project; this row
 * holds which agent, where it runs and the transcript. The conversation row exists so the agent's file
 * writes can be tracked in `file_changes` like Locus's own. Deleting the chat deletes this row.
 */
@Entity(
    tableName = "external_agent_chats",
    foreignKeys = [ForeignKey(ConversationEntity::class, ["id"], ["conversationId"], onDelete = ForeignKey.CASCADE)],
)
data class ExternalAgentChatEntity(
    @PrimaryKey val conversationId: String,
    /** A built-in agent's id (the ACP registry's) or a custom agent's. */
    val agentId: String,
    /** The SSH machine it runs on ([dev.locus.core.model.SshHost.id]); null: Locus's Linux on the phone. */
    val hostId: String?,
    /** The session's working folder, absolute, as the agent sees it. */
    val cwd: String,
    /** The agent's session id, for session/load; null until a session started. */
    val acpSessionId: String?,
    /** The transcript as JSON (ExternalTranscript in core/data). */
    val transcript: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/** An external-agent chat for the Agents screen's list. */
data class ExternalAgentChatRow(
    val conversationId: String,
    val title: String,
    val projectId: String?,
    val agentId: String,
    val hostId: String?,
    val updatedAt: Long,
    /** The session's working folder ([ExternalAgentChatEntity.cwd]). */
    val cwd: String,
)

// One function per query on the table, and [load] that joins three of them.
@Suppress("TooManyFunctions")
@Dao
interface ExternalAgentChatDao {
    /** The row with its whole transcript in one value: only for one known to be small. Anything else reads it with [load]. */
    @Query("SELECT * FROM external_agent_chats WHERE conversationId = :id")
    suspend fun get(id: String): ExternalAgentChatEntity?

    /**
     * The row, its transcript read in parts of [TRANSCRIPT_PART_BYTES] when it's larger, in one transaction so the parts are of one
     * value. Android's CursorWindow takes at most 2 MB a row, and a transcript saved before Locus capped them may be
     * larger: read this way, it opens whatever SQLite driver reads it.
     */
    @Transaction
    suspend fun load(id: String): ExternalAgentChatEntity? {
        val size = transcriptBytes(id) ?: return null
        return if (size <= TRANSCRIPT_PART_BYTES) get(id) else head(id)?.copy(transcript = readParts(id, size, TRANSCRIPT_PART_BYTES).decodeToString())
    }

    /** The transcript's size in bytes as stored (UTF-8: `length()` of TEXT counts characters, of a BLOB bytes); null when the chat is gone. */
    @Query(EXTERNAL_TRANSCRIPT_BYTES)
    suspend fun transcriptBytes(id: String): Long?

    /**
     * [count] bytes of the stored transcript from byte [start] (1-based). Counted in bytes, so a part never passes
     * [count] whatever the text; a part may end inside a character, and [load] joins the bytes before decoding.
     */
    @Query(EXTERNAL_TRANSCRIPT_PART)
    suspend fun transcriptPart(id: String, start: Long, count: Int): ByteArray?

    /** The row with an empty transcript, for [load]. */
    @Query("SELECT conversationId, agentId, hostId, cwd, acpSessionId, '' AS transcript, createdAt, updatedAt FROM external_agent_chats WHERE conversationId = :id")
    suspend fun head(id: String): ExternalAgentChatEntity?

    @Upsert
    suspend fun upsert(chat: ExternalAgentChatEntity)

    @Upsert
    suspend fun upsertConversation(chat: ConversationEntity)

    /**
     * "Continue on…" (docs/design/external-agents.md): the new chat ([chat], [row]) and the old one's [transcript], which
     * says where it went on, in one step: wherever Android ends Locus, both are there or neither.
     */
    @Transaction
    suspend fun continueIn(chat: ConversationEntity, row: ExternalAgentChatEntity, oldId: String, transcript: String) {
        upsertConversation(chat)
        upsert(row)
        setTranscript(oldId, transcript, row.createdAt)
    }

    /** Drops the agent's row of a chat that goes back to being Locus's (ConversationRepository.unadoptAgent). */
    @Query("DELETE FROM external_agent_chats WHERE conversationId = :id")
    suspend fun delete(id: String)

    @Query("UPDATE external_agent_chats SET acpSessionId = :sessionId, updatedAt = :at WHERE conversationId = :id")
    suspend fun setSession(id: String, sessionId: String?, at: Long)

    @Query("UPDATE external_agent_chats SET transcript = :transcript, updatedAt = :at WHERE conversationId = :id")
    suspend fun setTranscript(id: String, transcript: String, at: Long)

    /** The chat that already goes on with [agentId]'s session [sessionId] in the same place ([hostId] null: the phone), if any. */
    @Query("SELECT conversationId FROM external_agent_chats WHERE agentId = :agentId AND hostId IS :hostId AND acpSessionId = :sessionId LIMIT 1")
    suspend fun findBySession(agentId: String, hostId: String?, sessionId: String): String?

    /** Newest first, with the title and project from the chat's conversation row. */
    @Query(
        "SELECT e.conversationId, c.title, c.projectId, e.agentId, e.hostId, e.updatedAt, e.cwd FROM external_agent_chats e " +
            "JOIN conversations c ON c.id = e.conversationId ORDER BY e.updatedAt DESC",
    )
    fun observeRows(): Flow<List<ExternalAgentChatRow>>

    /**
     * Chats the user never wrote in: no `user` item in the transcript, nor the `handoff` one goes on from (JSON1 over `$.items`, whose entries
     * carry kotlinx's class discriminator `type`). Lists hide them as they hide empty Locus chats. A transcript that isn't
     * JSON counts as written.
     */
    @Query(EXTERNAL_EMPTY_IDS)
    fun observeEmptyIds(): Flow<List<String>>

    /**
     * Chats whose transcript may have the word [folded] (lower case, no accents), as a first cut for search: the caller
     * matches the words in the transcript's text, since this also sees the JSON around it. SQLite folds the case of
     * ASCII only and knows no accents, so every transcript with a character outside ASCII passes.
     * Ids only: the caller reads each with [load], so no transcript has to fit in one value.
     */
    @Query(EXTERNAL_SEARCH_TEXT)
    suspend fun searchText(folded: String): List<String>
}

/**
 * [size] bytes of [id]'s transcript, [partBytes] at a time. Fewer bytes than that would be cut-off JSON, which reads
 * as an empty transcript and its next save would replace the real one: that fails instead.
 */
private suspend fun ExternalAgentChatDao.readParts(id: String, size: Long, partBytes: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream(size.toInt())
    var start = 1L
    while (start <= size) {
        val part = transcriptPart(id, start, partBytes)
        if (part == null || part.isEmpty()) break
        out.write(part)
        start += part.size
    }
    check(out.size().toLong() == size) { "Read ${out.size()} of the transcript's $size bytes" }
    return out.toByteArray()
}

/** [ExternalAgentChatDao.observeEmptyIds]; a constant so its SQL is tested on a real SQLite. */
const val EXTERNAL_EMPTY_IDS = "SELECT conversationId FROM external_agent_chats WHERE CASE WHEN json_valid(transcript) THEN NOT EXISTS " +
    "(SELECT 1 FROM json_each(external_agent_chats.transcript, '$.items') WHERE json_extract(value, '$.type') IN ('user', 'handoff')) ELSE 0 END"

/** [ExternalAgentChatDao.searchText], newest first. */
const val EXTERNAL_SEARCH_TEXT = "SELECT conversationId FROM external_agent_chats WHERE instr(lower(transcript), :folded) > 0 " +
    "OR length(CAST(transcript AS BLOB)) > length(transcript) ORDER BY updatedAt DESC"

/** [ExternalAgentChatDao.transcriptBytes]: CAST to BLOB, so `length()` counts the UTF-8 bytes SQLite keeps. */
const val EXTERNAL_TRANSCRIPT_BYTES = "SELECT length(CAST(transcript AS BLOB)) FROM external_agent_chats WHERE conversationId = :id"

/** [ExternalAgentChatDao.transcriptPart]: `substr()` of a BLOB counts bytes. */
const val EXTERNAL_TRANSCRIPT_PART = "SELECT substr(CAST(transcript AS BLOB), :start, :count) FROM external_agent_chats WHERE conversationId = :id"

/** [ExternalAgentChatDao.load]'s part: 512 KB, a quarter of a CursorWindow. */
const val TRANSCRIPT_PART_BYTES = 512 * 1024
