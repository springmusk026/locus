package dev.locus.core.testing

import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.ScheduledTaskDao

/**
 * [real] with the times the app takes from the machine's clock replaced by [clock]'s: when a chat was made, which orders a
 * task's run chats, and when a task last ran, which decides whether its result was read. A fast test makes several in one
 * millisecond, where on a phone minutes lie between them.
 */
class StampedDaos(private val real: LocusDaos, private val clock: () -> Long) : LocusDaos by real {
    override val conversationDao: ConversationDao = object : ConversationDao by real.conversationDao {
        /** Locus's own chats are upserted only as they are made. */
        override suspend fun upsert(conversation: ConversationEntity) =
            clock().let { real.conversationDao.upsert(conversation.copy(createdAt = it, updatedAt = it)) }
    }

    override val scheduledTaskDao: ScheduledTaskDao = object : ScheduledTaskDao by real.scheduledTaskDao {
        override suspend fun setLastRun(id: String, at: Long, conversationId: String, summary: String?, outcome: String, noNews: Boolean) =
            real.scheduledTaskDao.setLastRun(id, clock(), conversationId, summary, outcome, noNews)
    }
}
