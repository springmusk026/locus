package dev.locus.core.testing

import dev.locus.core.database.AuditDao
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ExternalAgentChatDao
import dev.locus.core.database.FileChangeDao
import dev.locus.core.database.MessageDao
import dev.locus.core.database.ProjectDao
import dev.locus.core.database.ProposalDao
import dev.locus.core.database.ReachMeOutboxDao
import dev.locus.core.database.ReceiptDao
import dev.locus.core.database.ScheduledTaskDao
import dev.locus.core.database.TaskRunDao
import dev.locus.core.database.TriggerEventDao
import dev.locus.core.database.UsageEventDao

/**
 * Every DAO the app's Hilt graph hands out. [TestGraph] is built on these: [FakeDatabase]'s in memory, or the
 * real Room ones over a file ([RoomFile]), each wrapped by [Steps] when a test stops the work at a write.
 */
interface LocusDaos {
    val projectDao: ProjectDao
    val conversationDao: ConversationDao
    val externalAgentChatDao: ExternalAgentChatDao
    val messageDao: MessageDao
    val auditDao: AuditDao
    val scheduledTaskDao: ScheduledTaskDao
    val proposalDao: ProposalDao
    val reachMeOutboxDao: ReachMeOutboxDao
    val triggerEventDao: TriggerEventDao
    val usageEventDao: UsageEventDao
    val fileChangeDao: FileChangeDao
    val taskRunDao: TaskRunDao
    val receiptDao: ReceiptDao
}
