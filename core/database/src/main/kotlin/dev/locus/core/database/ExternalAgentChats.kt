package dev.locus.core.database

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * An external-agent chat (v22, docs/design/external-agents.md): a chat with a coding agent Locus drives
 * over the Agent Client Protocol. Its `conversations` row is hidden (kept out of the chat list, search,
 * history and the recent-chats block of Locus's own prompt) and holds the title and project; this row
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
)

@Dao
interface ExternalAgentChatDao {
    @Query("SELECT * FROM external_agent_chats WHERE conversationId = :id")
    suspend fun get(id: String): ExternalAgentChatEntity?

    @Upsert
    suspend fun upsert(chat: ExternalAgentChatEntity)

    @Query("UPDATE external_agent_chats SET acpSessionId = :sessionId, updatedAt = :at WHERE conversationId = :id")
    suspend fun setSession(id: String, sessionId: String?, at: Long)

    @Query("UPDATE external_agent_chats SET transcript = :transcript, updatedAt = :at WHERE conversationId = :id")
    suspend fun setTranscript(id: String, transcript: String, at: Long)

    /** The chat that already goes on with [agentId]'s session [sessionId] in the same place ([hostId] null: the phone), if any. */
    @Query("SELECT conversationId FROM external_agent_chats WHERE agentId = :agentId AND hostId IS :hostId AND acpSessionId = :sessionId LIMIT 1")
    suspend fun findBySession(agentId: String, hostId: String?, sessionId: String): String?

    /** Newest first, with the title and project from the chat's conversation row. */
    @Query(
        "SELECT e.conversationId, c.title, c.projectId, e.agentId, e.hostId, e.updatedAt FROM external_agent_chats e " +
            "JOIN conversations c ON c.id = e.conversationId ORDER BY e.updatedAt DESC",
    )
    fun observeRows(): Flow<List<ExternalAgentChatRow>>
}
