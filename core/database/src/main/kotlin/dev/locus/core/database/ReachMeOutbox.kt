package dev.locus.core.database

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Update
import kotlinx.coroutines.flow.Flow

/**
 * A task result one reach-me channel didn't take (v27), waiting to be sent again (docs/design/reach-me-channels.md,
 * "Outbox"). One row per result and channel. It holds the channel's name only ("ntfy", "Telegram", …): the credentials
 * stay in the vault and are read when it's sent. [title] and [body] were scrubbed of vault values and token-shaped text
 * before they were stored. No foreign key: a run chat that retention deletes doesn't take a queued result with it.
 */
@Entity(
    tableName = "reach_me_outbox",
    indices = [Index("taskId"), Index(value = ["state", "nextAttemptAt"])],
)
data class ReachMeOutboxEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    /** The run's chat. */
    val conversationId: String,
    /** The `ReachMe.Outcome.channel` name. */
    val channel: String,
    val title: String?,
    val body: String,
    val createdAt: Long,
    /** After this it's given up; a manual retry moves it on. */
    val expiresAt: Long,
    /** Sends tried so far, the first one included. */
    val attempts: Int,
    val nextAttemptAt: Long,
    /** [QUEUED], [SENDING], [DELIVERED] or [GAVE_UP]. */
    val state: String,
    /** Why the last send failed, as the channel said it (already without its secret). */
    val lastError: String?,
    val updatedAt: Long,
) {
    companion object {
        const val QUEUED = "QUEUED"
        const val SENDING = "SENDING"
        const val DELIVERED = "DELIVERED"
        const val GAVE_UP = "GAVE_UP"
    }
}

@Dao
interface ReachMeOutboxDao {
    @Insert
    suspend fun insert(rows: List<ReachMeOutboxEntity>)

    @Update
    suspend fun update(rows: List<ReachMeOutboxEntity>)

    /** Queued rows due by [now], and sending rows last touched at or before [staleBefore] (the process died mid-send); oldest first. */
    @Query(OUTBOX_DUE)
    suspend fun due(now: Long, staleBefore: Long): List<ReachMeOutboxEntity>

    /**
     * When the next queued row is due, or a sending one goes stale ([staleAfter] after it was touched, the moment [due]
     * takes it); null when none waits.
     */
    @Query(OUTBOX_NEXT_DUE)
    suspend fun nextDue(staleAfter: Long): Long?

    /** [taskId]'s rows, oldest first. */
    @Query("SELECT * FROM reach_me_outbox WHERE taskId = :taskId ORDER BY createdAt, id")
    suspend fun forTask(taskId: String): List<ReachMeOutboxEntity>

    /** Every row (pruned ones are gone), oldest first. */
    @Query("SELECT * FROM reach_me_outbox ORDER BY createdAt, id")
    fun observeAll(): Flow<List<ReachMeOutboxEntity>>

    @Query("DELETE FROM reach_me_outbox WHERE taskId = :taskId")
    suspend fun deleteForTask(taskId: String)

    /** Deletes delivered rows last changed before [deliveredBefore] and given-up ones before [gaveUpBefore]. */
    @Query(OUTBOX_PRUNE)
    suspend fun prune(deliveredBefore: Long, gaveUpBefore: Long): Int

    /** The task whose run chat [conversationId] is: the chat's own link, else the task that ran (or is running) in it. */
    @Query(TASK_FOR_CHAT)
    suspend fun taskForChat(conversationId: String): String?
}

/** [ReachMeOutboxDao.due]'s query; `ReachMeOutboxSqlTest` runs it on a real SQLite. */
const val OUTBOX_DUE = "SELECT * FROM reach_me_outbox WHERE (state = 'QUEUED' AND nextAttemptAt <= :now) " +
    "OR (state = 'SENDING' AND updatedAt <= :staleBefore) ORDER BY createdAt, id"

/** [ReachMeOutboxDao.nextDue]'s query. */
const val OUTBOX_NEXT_DUE = "SELECT MIN(CASE WHEN state = 'QUEUED' THEN nextAttemptAt ELSE updatedAt + :staleAfter END) FROM reach_me_outbox " +
    "WHERE state IN ('QUEUED', 'SENDING')"

/** [ReachMeOutboxDao.prune]'s query. */
const val OUTBOX_PRUNE = "DELETE FROM reach_me_outbox WHERE (state = 'DELIVERED' AND updatedAt < :deliveredBefore) " +
    "OR (state = 'GAVE_UP' AND updatedAt < :gaveUpBefore)"

/** [ReachMeOutboxDao.taskForChat]'s query. */
const val TASK_FOR_CHAT = "SELECT COALESCE((SELECT runOfTaskId FROM conversations WHERE id = :conversationId), " +
    "(SELECT id FROM scheduled_tasks WHERE lastConversationId = :conversationId OR runConversationId = :conversationId LIMIT 1))"

/** What a restore runs on the staged database: a backup's queued results stay on the phone that made it. */
const val CLEAR_RESTORED_OUTBOX = "DELETE FROM reach_me_outbox"
