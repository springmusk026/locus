package dev.locus.core.database

import androidx.room3.Dao
import androidx.room3.Embedded
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import dev.locus.core.model.TASK_BUDGET_ENTRY
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {
    /**
     * Every conversation, helper (sub-agent) chats included. For analytics; lists use [observeVisible].
     * Without the system prompt ([LIST_COLUMNS]).
     */
    @Query("SELECT $LIST_COLUMNS FROM conversations ORDER BY pinned DESC, updatedAt DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    /**
     * The user's Locus chats, without hidden helper, temporary and external-agent chats: what the model may
     * see (recent chats, chat_history, memory suggestions, recovery). Lists use [observeListed]. Without the
     * system prompt ([LIST_COLUMNS]).
     */
    @Query("SELECT $LIST_COLUMNS FROM conversations WHERE hidden = 0 ORDER BY pinned DESC, updatedAt DESC")
    fun observeVisible(): Flow<List<ConversationEntity>>

    /**
     * The chats the user's lists show (home, search, projects, launcher shortcuts): [observeVisible]'s, plus
     * external-agent chats (hidden, so model-facing paths never see them; docs/design/unified-agent-chats.md).
     * Never for anything the model reads. Without the system prompt ([LIST_COLUMNS]).
     */
    @Query(OBSERVE_LISTED)
    fun observeListed(): Flow<List<ConversationEntity>>

    /** Helper chats started by [parentId], oldest first. Read-only. */
    @Query("SELECT * FROM conversations WHERE parentConversationId = :parentId ORDER BY createdAt")
    suspend fun children(parentId: String): List<ConversationEntity>

    /** The helper chat started by the parent's call [callId]. */
    @Query("SELECT * FROM conversations WHERE parentCallId = :callId LIMIT 1")
    fun observeByParentCall(callId: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE parentCallId = :callId LIMIT 1")
    suspend fun byParentCall(callId: String): ConversationEntity?

    /** Helper chats in [status] (e.g. still "running" after the app was killed). */
    @Query("SELECT * FROM conversations WHERE hidden = 1 AND agentStatus = :status")
    suspend fun helpersWithStatus(status: String): List<ConversationEntity>

    /**
     * Temporary chats: hidden like a helper's chat, but the user's own (no parent). See
     * `Conversation.temporary` and docs/design/temporary-chats.md. External-agent chats are hidden too
     * (docs/design/external-agents.md) and aren't temporary.
     */
    @Query(
        "SELECT * FROM conversations WHERE hidden = 1 AND parentConversationId IS NULL " +
            "AND NOT EXISTS (SELECT 1 FROM external_agent_chats e WHERE e.conversationId = conversations.id)",
    )
    suspend fun temporaryChats(): List<ConversationEntity>

    @Query("SELECT COUNT(*) FROM conversations WHERE parentConversationId = :parentId AND agentType = :type")
    suspend fun countChildren(parentId: String, type: String): Int

    @Query("UPDATE conversations SET agentStatus = :status WHERE id = :id")
    suspend fun setAgentStatus(id: String, status: String)

    @Query("UPDATE conversations SET pinned = :pinned WHERE id = :id")
    suspend fun setPinned(id: String, pinned: Boolean)

    @Query("SELECT * FROM conversations WHERE id = :id")
    fun observe(id: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun get(id: String): ConversationEntity?

    @Upsert
    suspend fun upsert(conversation: ConversationEntity)

    @Query("UPDATE conversations SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touch(id: String, updatedAt: Long)

    @Query("UPDATE conversations SET providerId = :providerId WHERE id = :id")
    suspend fun setProvider(id: String, providerId: String)

    @Query("UPDATE conversations SET modelOverride = :model WHERE id = :id")
    suspend fun setModelOverride(id: String, model: String?)

    /** The models chats of [providerId] chose over its default, each once: "your models" starts with them. Read-only. */
    @Query("SELECT DISTINCT modelOverride FROM conversations WHERE providerId = :providerId AND modelOverride IS NOT NULL AND modelOverride != ''")
    suspend fun modelOverrides(providerId: String): List<String>

    @Query("UPDATE conversations SET effort = :effort WHERE id = :id")
    suspend fun setEffort(id: String, effort: String?)

    /**
     * Gives [effort] to the chats that follow [providerId]'s own effort and already have messages, so a change
     * to the provider's setting doesn't change their requests. [orphans]: the provider is also the one chats
     * without a provider, or with one removed (not in [known]), fall back to. Helper chats are left out.
     */
    @Query(
        "UPDATE conversations SET effort = :effort WHERE effort IS NULL AND parentConversationId IS NULL " +
            "AND EXISTS (SELECT 1 FROM messages WHERE messages.conversationId = conversations.id) " +
            "AND (providerId = :providerId OR (:orphans AND (providerId IS NULL OR providerId NOT IN (:known))))",
    )
    suspend fun keepEffort(providerId: String, orphans: Boolean, known: List<String>, effort: String): Int

    @Query("UPDATE conversations SET planMode = :on WHERE id = :id")
    suspend fun setPlanMode(id: String, on: Boolean)

    @Query("UPDATE conversations SET chatOnly = :on WHERE id = :id")
    suspend fun setChatOnly(id: String, on: Boolean)

    @Query("UPDATE conversations SET toolDiscovery = :version WHERE id = :id")
    suspend fun setToolDiscovery(id: String, version: String?)

    /**
     * Makes an empty chat a coding agent's or Locus's again (docs/design/unified-agent-chats.md, "Picking an
     * agent"): an agent chat is hidden like a helper's. Only through ConversationRepository.adoptForAgent and
     * unadoptAgent, which check that nothing was sent.
     */
    @Query("UPDATE conversations SET agentType = :agentType, hidden = :hidden WHERE id = :id")
    suspend fun setAgentType(id: String, agentType: String?, hidden: Boolean)

    @Query("UPDATE conversations SET disabledTools = :keys WHERE id = :id")
    suspend fun setDisabledTools(id: String, keys: String)

    /** Puts a chat in a project (or takes it out with nulls). Only for chats with no messages; see ConversationRepository.moveToProject. */
    @Query("UPDATE conversations SET projectId = :projectId, projectMemory = :memory, systemPrompt = :systemPrompt, mcpFirst = :mcpFirst WHERE id = :id")
    suspend fun setProject(id: String, projectId: String?, memory: String?, systemPrompt: String, mcpFirst: String)

    /** Moves a deleted project's chats out of it; their frozen prompts stay as they are. */
    @Query("UPDATE conversations SET projectId = NULL WHERE projectId = :projectId")
    suspend fun releaseProject(projectId: String)

    /** Shows (and continues) the branch ending at [leafId]. */
    @Query("UPDATE conversations SET activeLeafId = :leafId WHERE id = :id")
    suspend fun setActiveLeaf(id: String, leafId: String?)

    @Query("UPDATE conversations SET title = :title WHERE id = :id")
    suspend fun rename(id: String, title: String)

    /**
     * Names a scheduled or event-triggered run's new chat and marks it as task [taskId]'s run chat
     * ([ConversationEntity.runOfTaskId]), in one statement.
     */
    @Query("UPDATE conversations SET title = :title, runOfTaskId = :taskId WHERE id = :id")
    suspend fun nameRunChat(id: String, title: String, taskId: String)

    /** The user touched run chat [id]: it is theirs now, never deleted by its task's retention. Returns the rows changed. */
    @Query("UPDATE conversations SET runOfTaskId = NULL WHERE id = :id AND runOfTaskId IS NOT NULL")
    suspend fun detachRun(id: String): Int

    /** Every chat linked to a task as its run chat, with its title. Read-only. */
    @Query("SELECT id, title, runOfTaskId FROM conversations WHERE runOfTaskId IS NOT NULL")
    suspend fun linkedRuns(): List<LinkedRunRow>

    /** [detachRun] for several chats (at most [RUN_CHAT_BATCH]), in one statement. */
    @Query("UPDATE conversations SET runOfTaskId = NULL WHERE id IN (:ids)")
    suspend fun detachRuns(ids: List<String>)

    /** Task [taskId]'s run chats, newest first, with what retention decides on ([RUN_CHATS]). Read-only. */
    @Query(RUN_CHATS)
    suspend fun runChats(taskId: String): List<RunChatRow>

    /** See [RUN_CHATS_STILL_PRUNABLE]. Read-only. */
    @Query(RUN_CHATS_STILL_PRUNABLE)
    suspend fun stillPrunable(taskId: String, ids: List<String>): List<String>

    /**
     * Deletes those of [ids] that are still task [taskId]'s untouched run chats ([stillPrunable]) with their helper
     * chats, in one transaction: one change for every list watching `conversations`, however many go. Returns the
     * chats deleted, helpers included.
     */
    @Transaction
    suspend fun deleteRunChats(taskId: String, ids: List<String>): List<String> {
        val roots = ids.distinct().chunked(RUN_CHAT_BATCH).flatMap { stillPrunable(taskId, it) }
        val all = roots.flatMap { tree(it) }.distinct()
        all.chunked(RUN_CHAT_BATCH).forEach { deleteAll(it) }
        return all
    }

    /** Renames the chat only while its title is still [expected]; returns the rows changed (0 or 1). */
    @Query("UPDATE conversations SET title = :title WHERE id = :id AND title = :expected")
    suspend fun renameIf(id: String, expected: String, title: String): Int

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: String)

    /** Chat [id] and every helper chat under it, at any depth (a helper's own helpers); empty when [id] is gone. Read-only. */
    @Query(CHAT_TREE)
    suspend fun tree(id: String): List<String>

    /** Helper chats whose parent chat is gone, with the helpers under them (#532). Read-only. */
    @Query(ORPHAN_HELPERS)
    suspend fun orphanHelpers(): List<String>

    @Query("DELETE FROM conversations WHERE id IN (:ids)")
    suspend fun deleteAll(ids: List<String>)

    /** Those of [ids] that are chats still in the database. Read-only; at most a few hundred ids per call. */
    @Query("SELECT id FROM conversations WHERE id IN (:ids)")
    suspend fun existingIds(ids: List<String>): List<String>

    /**
     * Deletes chat [id] with all its helper chats, in one transaction (their messages and the rest go by cascade).
     * Returns the chats deleted.
     */
    @Transaction
    suspend fun deleteTree(id: String): List<String> {
        val ids = tree(id)
        if (ids.isNotEmpty()) deleteAll(ids)
        return ids
    }

    /** Deletes helper chats left without their parent ([orphanHelpers]), in one transaction. Returns them. */
    @Transaction
    suspend fun deleteOrphanHelpers(): List<String> {
        val ids = orphanHelpers()
        if (ids.isNotEmpty()) deleteAll(ids)
        return ids
    }

    /** [deleteTemporary]'s usage rows that outlive the chats. */
    @Insert
    suspend fun keepUsage(events: List<UsageEventEntity>)

    @Query("UPDATE usage_events SET conversationId = NULL WHERE conversationId IN (:ids)")
    suspend fun detachUsage(ids: List<String>)

    @Query("DELETE FROM audit_log WHERE conversationId IN (:ids)")
    suspend fun forgetAudit(ids: List<String>)

    /**
     * Deletes a temporary chat and its helpers ([ids]) keeping only what they cost (docs/design/temporary-chats.md), in
     * one transaction: [kept] (its replies' usage, linked to no chat) is added, its side requests' usage is unlinked, its
     * Activity entries and the chats go. A process that dies midway leaves all of it for the next sweep, so nothing is
     * counted twice and no helper is left behind.
     */
    @Transaction
    suspend fun deleteTemporary(ids: List<String>, kept: List<UsageEventEntity>) {
        if (kept.isNotEmpty()) keepUsage(kept)
        detachUsage(ids)
        forgetAudit(ids)
        deleteAll(ids)
    }

    /**
     * Chats imported from a ChatGPT or Claude export (their ids start with `imported-`; see
     * `dev.locus.core.model.ImportedChats`), with when they were last updated, so importing the same
     * export again skips them or replaces older copies. Read-only.
     */
    @Query("SELECT id, updatedAt, pinned FROM conversations WHERE id LIKE 'imported-%'")
    suspend fun importedStamps(): List<ImportedStamp>

    /** Chats with no messages at all, e.g. a "New chat" opened and left. Read-only. */
    @Query("SELECT id FROM conversations WHERE hidden = 0 AND NOT EXISTS (SELECT 1 FROM messages WHERE messages.conversationId = conversations.id)")
    fun observeEmptyIds(): Flow<List<String>>
}

@Dao
interface MessageDao {
    /**
     * How far a chat's transcript has got: its message count, newest [MessageEntity.seq] and active leaf,
     * read in one statement. Room re-runs it on every write to `messages` or `conversations` (it tracks
     * tables, not rows), but it reads a single row through the `conversationId` index, so a screen can
     * watch it cheaply and load messages only when it changes for its own chat. See
     * docs/design/transcript-reads.md.
     */
    @Query(
        "SELECT COUNT(*) AS count, COALESCE(MAX(seq), 0) AS maxSeq, " +
            "(SELECT activeLeafId FROM conversations WHERE id = :conversationId) AS activeLeafId " +
            "FROM messages WHERE conversationId = :conversationId",
    )
    fun observeVersion(conversationId: String): Flow<TranscriptVersion>

    /**
     * A chat's messages with [MessageEntity.seq] in (after, upTo], in order, for display: without
     * `rawPayload` (provider replay data the UI never reads) and `searchText`. Read-only; requests are
     * built from [tree], which keeps every column.
     */
    @Query(
        "SELECT seq, id, conversationId, role, partsJson, createdAt, format, usageJson, parentId, providerId, model, firstTokenMs, totalMs, fallbackFrom " +
            "FROM messages WHERE conversationId = :conversationId AND seq > :after AND seq <= :upTo ORDER BY seq",
    )
    suspend fun viewRows(conversationId: String, after: Long, upTo: Long): List<MessageViewRow>

    /**
     * A chat's messages with [MessageEntity.seq] in (after, upTo], in order, with only their role and, for a model
     * request, its usage and who answered: what a helper's row counts (its steps, tokens and spend), without reading
     * any message's content. Read-only.
     */
    @Query(MESSAGE_USAGE_ROWS)
    suspend fun usageRows(conversationId: String, after: Long, upTo: Long): List<MessageUsageRow>

    /**
     * Every message of a chat (all branches) in order, each with the chat's active leaf, with every
     * column: what model requests, recovery, compaction and forks read.
     */
    @Query(
        "SELECT messages.*, conversations.activeLeafId AS activeLeafId FROM messages " +
            "JOIN conversations ON conversations.id = messages.conversationId WHERE messages.conversationId = :conversationId ORDER BY messages.seq",
    )
    suspend fun tree(conversationId: String): List<TreeRow>

    @Insert
    suspend fun insert(message: MessageEntity)

    @Insert
    suspend fun insertAll(messages: List<MessageEntity>)

    /** The chat's active leaf if it's one of its messages, else its newest message; null for an empty chat. */
    @Query(
        "SELECT COALESCE((SELECT messages.id FROM messages JOIN conversations ON conversations.activeLeafId = messages.id " +
            "WHERE conversations.id = :conversationId AND messages.conversationId = :conversationId), " +
            "(SELECT id FROM messages WHERE conversationId = :conversationId ORDER BY seq DESC LIMIT 1))",
    )
    suspend fun leaf(conversationId: String): String?

    /**
     * Each of the user's chats ([ConversationDao.observeVisible]'s) with its [leaf] message's role and parts, and
     * nothing else: startup recovery reads only the chats whose last turn may not have finished, instead of every
     * chat's whole tree. Chats without messages are left out. Read-only. See [ACTIVE_LEAVES].
     */
    @Query(ACTIVE_LEAVES)
    suspend fun activeLeaves(): List<LeafRow>

    /**
     * Messages matching the FTS5 query [match], at most one per chat (its newest match), newest first,
     * each with a snippet of [tokens] tokens where matches sit between U+E000 and U+E001. The messages
     * [skip] aren't looked at. Read-only.
     * See [SEARCH_MESSAGES].
     */
    @Query(SEARCH_MESSAGES)
    suspend fun search(match: String, tokens: Int, limit: Int, skip: Collection<String>): List<MessageHitRow>

    /** A chat's message links and active leaf, without content: enough to find its active path. Read-only. */
    @Query(
        "SELECT messages.id AS id, messages.parentId AS parentId, conversations.activeLeafId AS activeLeafId FROM messages " +
            "JOIN conversations ON conversations.id = messages.conversationId WHERE messages.conversationId = :conversationId ORDER BY messages.seq",
    )
    suspend fun links(conversationId: String): List<LinkRow>

    @Query("SELECT parentId FROM messages WHERE id = :id")
    suspend fun parentOf(id: String): String?

    /** One message's parts; null when there is no such message. Read-only. */
    @Query("SELECT partsJson FROM messages WHERE id = :id")
    suspend fun partsOf(id: String): String?

    /**
     * The parts of every message, in any chat, whose JSON holds [fragment] as written (`instr`, so `%` and `_`
     * are plain characters): which kept files a connector-pictures folder's remaining messages still name
     * (docs/design/mcp-connectors.md, "Pictures in replies"). Read-only; scans the table, so only for a folder
     * whose chat is gone. See [MESSAGES_MENTIONING].
     */
    @Query(MESSAGES_MENTIONING)
    suspend fun partsMentioning(fragment: String): List<String>

    @Query("UPDATE conversations SET activeLeafId = :leafId, updatedAt = :updatedAt WHERE id = :conversationId")
    suspend fun moveLeaf(conversationId: String, leafId: String, updatedAt: Long)

    /** Adds [message] and makes it the chat's active leaf, atomically. */
    @Transaction
    suspend fun insertAsLeaf(message: MessageEntity, updatedAt: Long) {
        insert(message)
        moveLeaf(message.conversationId, message.id, updatedAt)
    }

    @Query("SELECT EXISTS(SELECT 1 FROM conversations WHERE id = :conversationId)")
    suspend fun chatExists(conversationId: String): Boolean

    /**
     * [insertAsLeaf] only while the chat is there, checked in the same transaction (#852): a run or helper still
     * stopping when its chat is deleted stores nothing after the delete. False when the chat is gone.
     */
    @Transaction
    suspend fun insertAsLeafIfChat(message: MessageEntity, updatedAt: Long): Boolean {
        if (!chatExists(message.conversationId)) return false
        insertAsLeaf(message, updatedAt)
        return true
    }

    /** Whether message [id] is stored, in any chat and on any branch. */
    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE id = :id)")
    suspend fun exists(id: String): Boolean

    @Upsert
    suspend fun upsertImportedConversation(conversation: ConversationEntity)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteImportedConversation(id: String)

    /**
     * Writes one imported chat (docs/design/import-chats.md): its row and all its messages, in one
     * transaction, so a cancelled or failed import never leaves half a chat. With [replacing], the older
     * copy of the same chat goes first (its messages with it, by cascade).
     */
    @Transaction
    suspend fun saveImportedChat(conversation: ConversationEntity, messages: List<MessageEntity>, replacing: Boolean) {
        if (replacing) deleteImportedConversation(conversation.id)
        upsertImportedConversation(conversation)
        insertAll(messages)
    }

    /** Stores a new chat that starts with messages (a fork) as [saveImportedChat] does: all of it or nothing. */
    suspend fun saveNewChat(conversation: ConversationEntity, messages: List<MessageEntity>) = saveImportedChat(conversation, messages, replacing = false)

    /**
     * Timing and usage of every message since [since], in order, without content. Read-only, for analytics.
     * Copies made by forking are left out: their requests were counted in the chat they came from.
     */
    @Query(MESSAGE_STATS)
    fun observeStats(since: Long): Flow<List<MessageStatRow>>

    /** [observeStats] of every message (Insights' All time), reading the table in order ([MESSAGE_STATS_ALL]). */
    @Query(MESSAGE_STATS_ALL)
    fun observeAllStats(): Flow<List<MessageStatRow>>
}

@Dao
interface UsageEventDao {
    @Insert
    suspend fun insert(event: UsageEventEntity)

    @Insert
    suspend fun insertAll(events: List<UsageEventEntity>)

    /**
     * Keeps a chat's side requests when the chat is deleted (a temporary chat): their counts and cost stay
     * in Insights, no longer linked to any chat. Without this, deleting the chat would cascade them away.
     */
    @Query("UPDATE usage_events SET conversationId = NULL WHERE conversationId = :conversationId")
    suspend fun detach(conversationId: String)

    /** Side requests since [since], oldest first. Read-only, for analytics. */
    @Query("SELECT * FROM usage_events WHERE createdAt >= :since ORDER BY seq")
    fun observeSince(since: Long): Flow<List<UsageEventEntity>>
}

@Dao
interface ScheduledTaskDao {
    @Query("SELECT * FROM scheduled_tasks ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<ScheduledTaskEntity>>

    @Query("SELECT * FROM scheduled_tasks WHERE id = :id")
    suspend fun get(id: String): ScheduledTaskEntity?

    /** For a new task (or a restore). Changes to an existing one go through the column updates below, so they never overwrite a run's marker. */
    @Upsert
    suspend fun upsert(task: ScheduledTaskEntity)

    @Query("DELETE FROM scheduled_tasks WHERE id = :id")
    suspend fun delete(id: String)

    /** Edits what and when the task runs, leaving its run columns alone. Returns the rows changed (0 when it's gone). */
    @Query(
        "UPDATE scheduled_tasks SET title = :title, prompt = :prompt, intervalMinutes = :intervalMinutes, " +
            "requiresCharging = :requiresCharging, unmeteredOnly = :unmeteredOnly, batteryNotLow = :batteryNotLow WHERE id = :id",
    )
    suspend fun setDefinition(
        id: String,
        title: String,
        prompt: String,
        intervalMinutes: Long,
        requiresCharging: Boolean,
        unmeteredOnly: Boolean,
        batteryNotLow: Boolean,
    ): Int

    @Query("UPDATE scheduled_tasks SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean): Int

    /** How many run chats the task keeps ([ScheduledTaskEntity.keepRuns]; 0 keeps all). */
    @Query("UPDATE scheduled_tasks SET keepRuns = :keepRuns WHERE id = :id")
    suspend fun setKeepRuns(id: String, keepRuns: Int): Int

    /** Sets what starts the task (null: its schedule), leaving its run columns alone. A new trigger starts with no state. */
    @Query("UPDATE scheduled_tasks SET triggerJson = :triggerJson, triggerStateJson = NULL WHERE id = :id")
    suspend fun setTrigger(id: String, triggerJson: String?): Int

    /** Records where the trigger's source stands (its cursor, how the last check went). */
    @Query("UPDATE scheduled_tasks SET triggerStateJson = :stateJson WHERE id = :id")
    suspend fun setTriggerState(id: String, stateJson: String?): Int

    /** The user has seen task [id]'s latest result in Needs you (opened or dismissed it). */
    @Query("UPDATE scheduled_tasks SET lastSeenRunAt = lastRunAt WHERE id = :id")
    suspend fun markSeen(id: String): Int

    /** The user opened chat [conversationId]: the latest result of a task whose last run wrote it counts as seen. */
    @Query("UPDATE scheduled_tasks SET lastSeenRunAt = lastRunAt WHERE lastConversationId = :conversationId AND lastRunAt IS NOT NULL")
    suspend fun markSeenForChat(conversationId: String): Int

    /** Every task's latest result counts as seen ("Mark all read"). */
    @Query("UPDATE scheduled_tasks SET lastSeenRunAt = lastRunAt WHERE lastRunAt IS NOT NULL")
    suspend fun markAllSeen(): Int

    /**
     * Records how a run ended, leaving the marker alone. [noNews] sets `lastNoNews`; a no-news run is marked seen
     * (`lastSeenRunAt = :at`) so it isn't an unread result in Needs you. A no-news run never replaces an earlier
     * unread result (`lastRunAt` set and `lastSeenRunAt` null or older): then no column changes, and the unread news
     * stays the task's last result. The right side of each assignment reads the row as it was before this update.
     */
    @Query(
        "UPDATE scheduled_tasks SET lastNoNews = :noNews, " +
            "lastSeenRunAt = CASE WHEN :noNews = 1 THEN :at ELSE lastSeenRunAt END, " +
            "lastRunAt = :at, lastConversationId = :conversationId, lastSummary = :summary, lastOutcome = :outcome WHERE id = :id " +
            "AND NOT (:noNews = 1 AND lastRunAt IS NOT NULL AND (lastSeenRunAt IS NULL OR lastSeenRunAt < lastRunAt))",
    )
    suspend fun setLastRun(id: String, at: Long, conversationId: String, summary: String?, outcome: String, noNews: Boolean)

    /** When a finished run notifies ([ScheduledTaskEntity.notifyMode], a `TaskNotify` name). */
    @Query("UPDATE scheduled_tasks SET notifyMode = :mode WHERE id = :id")
    suspend fun setNotify(id: String, mode: String): Int

    /** See [CLAIM_RUN]. Returns the rows changed: 1 when [workId] now holds the task, 0 when another run does. */
    @Query(CLAIM_RUN)
    suspend fun claimRunRow(id: String, workId: String, now: Long, staleBefore: Long): Int

    /**
     * Claims task [id] for work [workId] in one transaction (see [CLAIM_RUN]). Returns the row as it was
     * just before the claim, so the caller knows whose stale marker it replaced, or null when the claim
     * failed because another run holds the task (or it's gone).
     */
    @Transaction
    suspend fun claimRun(id: String, workId: String, now: Long, staleBefore: Long): ScheduledTaskEntity? {
        val before = get(id) ?: return null
        return if (claimRunRow(id, workId, now, staleBefore) == 1) before else null
    }

    /** Names the chat the claimed run sends its prompt to; 0 rows when [workId] no longer holds the task. */
    @Query(SET_RUN_CONVERSATION)
    suspend fun setRunConversation(id: String, workId: String, conversationId: String): Int

    /** Clears the marker, only while [workId] holds it (another run may have taken over a stale one). */
    @Query(RELEASE_RUN)
    suspend fun releaseRun(id: String, workId: String): Int
}

/**
 * Every column of `conversations` but the system prompt, read as empty: chat lists (home, Needs you, launcher
 * shortcuts, Insights) re-run on every message write, and the prompt frozen into each chat is its largest
 * column. A [ConversationEntity] read this way has `systemPrompt = ""`: anything that builds a request reads
 * the chat with [ConversationDao.get] or [ConversationDao.observe].
 */
const val LIST_COLUMNS = "id, title, providerId, '' AS systemPrompt, createdAt, updatedAt, pinned, modelOverride, effort, planMode, " +
    "disabledTools, parentConversationId, parentCallId, agentType, agentStatus, hidden, activeLeafId, mcpFirst, projectId, " +
    "projectMemory, toolDiscovery, chatOnly, runOfTaskId"

/**
 * One run chat of a task as retention sees it ([ConversationDao.runChats]): flags only, no message read.
 * [userMessages] counts the user-role messages with words or files in them ([MessageEntity.searchText]), on every
 * branch: a run writes one, its prompt; Locus's own notes (a completion check, a rule's result, an approved
 * proposal's outcome) and compaction checkpoints have none. [waiting]: a proposal of it is still shown in Needs you
 * (not dismissed, status not DONE or DECLINED: pending, running, failed, interrupted or stale; proposals go with their
 * chat). [inFlight]: never deleted, but counted as one of the newest: a run writes to it now (a task's marker names it,
 * or a turn in it hasn't ended), or some task points at it as its last result (`scheduled_tasks.lastConversationId`:
 * an unread result that later no-news runs didn't replace, and "Open last run").
 */
data class RunChatRow(val id: String, val pinned: Boolean, val userMessages: Int, val waiting: Boolean, val inFlight: Boolean)

/** A chat linked to task [runOfTaskId] ([ConversationDao.linkedRuns]). */
data class LinkedRunRow(val id: String, val title: String, val runOfTaskId: String)

/** User-role messages with words or files in them that a run writes itself: its prompt ([RunChatRow.userMessages]). */
const val RUN_OWN_USER_MESSAGES = 1

private const val RUN_USER_MESSAGES = "(SELECT COUNT(*) FROM messages m WHERE m.conversationId = c.id AND m.role = 'USER' AND m.searchText IS NOT NULL)"

/** A proposal Needs you still shows: not dismissed and not settled (DONE, DECLINED), so also FAILED, INTERRUPTED and STALE. */
private const val RUN_PROPOSAL_SHOWN = "EXISTS (SELECT 1 FROM proposals p WHERE p.conversationId = c.id AND p.dismissed = 0 AND p.status NOT IN ('DONE', 'DECLINED'))"

/** Some task's last result is this chat (`lastConversationId`): "Open last run" and the unread result in Needs you need it. */
private const val RUN_IS_LAST_RESULT = "EXISTS (SELECT 1 FROM scheduled_tasks t WHERE t.lastConversationId = c.id)"
private const val RUN_WAITING = RUN_PROPOSAL_SHOWN
private const val RUN_IN_FLIGHT = "(EXISTS (SELECT 1 FROM scheduled_tasks t WHERE t.runConversationId = c.id) OR $RUN_IS_LAST_RESULT " +
    "OR EXISTS (SELECT 1 FROM task_runs r WHERE r.conversationId = c.id AND r.endedAt IS NULL))"

/**
 * Behind [ConversationDao.runChats]: task :taskId's run chats, newest first. Each flag is an indexed lookup
 * (messages, proposals and task_runs by conversationId); no transcript is read.
 */
const val RUN_CHATS = "SELECT c.id AS id, c.pinned AS pinned, $RUN_USER_MESSAGES AS userMessages, $RUN_WAITING AS waiting, " +
    "$RUN_IN_FLIGHT AS inFlight FROM conversations c WHERE c.runOfTaskId = :taskId AND c.parentConversationId IS NULL " +
    "ORDER BY c.createdAt DESC, c.id DESC"

/**
 * Behind [ConversationDao.stillPrunable]: of [ids], the chats that are still task :taskId's untouched run chats, checked
 * in the statement that comes right before their delete ([ConversationDao.deleteRunChats]): not pinned, not detached
 * (sent in, renamed, locked), no reply of the user's stored, nothing waiting in Needs you, not a task's last result, no run writing to them.
 */
const val RUN_CHATS_STILL_PRUNABLE = "SELECT c.id FROM conversations c WHERE c.id IN (:ids) AND c.runOfTaskId = :taskId " +
    "AND c.parentConversationId IS NULL AND c.pinned = 0 AND $RUN_USER_MESSAGES <= $RUN_OWN_USER_MESSAGES " +
    "AND NOT $RUN_WAITING AND NOT $RUN_IN_FLIGHT"

/** [MessageDao.partsMentioning]: the parts of the messages whose JSON holds `:fragment` exactly. */
const val MESSAGES_MENTIONING = "SELECT partsJson FROM messages WHERE instr(partsJson, :fragment) > 0"

/** How many ids one statement of [ConversationDao.deleteRunChats] takes, well under SQLite's bound-variable limit. */
const val RUN_CHAT_BATCH = 500

/** [ConversationDao.observeListed]; a constant so its SQL is tested on a real SQLite. */
const val OBSERVE_LISTED = "SELECT $LIST_COLUMNS FROM conversations WHERE hidden = 0 OR (agentType = 'external-agent' " +
    "AND EXISTS (SELECT 1 FROM external_agent_chats e WHERE e.conversationId = conversations.id)) ORDER BY pinned DESC, updatedAt DESC"

/**
 * The single-flight claim behind [ScheduledTaskDao.claimRun]: one statement, so two workers starting the
 * same task at once (the schedule and Run now) can't both take it. It succeeds when no run holds the task,
 * when the holder's marker is stale (started at or before [staleBefore]: no worker lives that long), or when
 * [workId] itself holds it without a chat yet (it claimed, then died before sending anything). A claim
 * has no chat (`runConversationId` NULL) until [ScheduledTaskDao.setRunConversation] names one.
 */
/** [ConversationDao.tree]: the chat, then its helpers level by level (UNION, so a loop in the rows can't run forever). */
const val CHAT_TREE = "WITH RECURSIVE tree(id) AS (SELECT id FROM conversations WHERE id = :id " +
    "UNION SELECT c.id FROM conversations c JOIN tree t ON c.parentConversationId = t.id) SELECT id FROM tree"

/** [ConversationDao.orphanHelpers]: helper chats whose parent row is gone, and every helper under them. */
const val ORPHAN_HELPERS = "WITH RECURSIVE tree(id) AS (SELECT c.id FROM conversations c WHERE c.parentConversationId IS NOT NULL " +
    "AND NOT EXISTS (SELECT 1 FROM conversations p WHERE p.id = c.parentConversationId) " +
    "UNION SELECT c.id FROM conversations c JOIN tree t ON c.parentConversationId = t.id) SELECT id FROM tree"

const val CLAIM_RUN = "UPDATE scheduled_tasks SET runWorkId = :workId, runConversationId = NULL, runStartedAt = :now " +
    "WHERE id = :id AND (runWorkId IS NULL OR runStartedAt IS NULL OR runStartedAt <= :staleBefore " +
    "OR (runWorkId = :workId AND runConversationId IS NULL))"

/** Behind [ScheduledTaskDao.setRunConversation]: only the run holding the task names its chat. */
const val SET_RUN_CONVERSATION = "UPDATE scheduled_tasks SET runConversationId = :conversationId WHERE id = :id AND runWorkId = :workId"

/** Behind [ScheduledTaskDao.releaseRun]: only the run holding the task releases it. */
const val RELEASE_RUN = "UPDATE scheduled_tasks SET runWorkId = NULL, runConversationId = NULL, runStartedAt = NULL WHERE id = :id AND runWorkId = :workId"

/**
 * The rest of [AuditDao.observeFiltered] once there is no text to search for: tool, decision, error and time
 * filters, newest first. Behind [AuditDao.observeBrowse] and its two chat variants.
 */
private const val AUDIT_BROWSE_FILTERS = "AND startedAt >= :since AND startedAt <= :until " +
    "AND (:allTools OR toolName IN (:tools)) " +
    // A task's budget entries carry the user's Continue / Stop as a decision, but aren't approvals.
    "AND (:allDecisions OR (decision IN (:decisions) AND toolName != '$TASK_BUDGET_ENTRY')) " +
    "AND (NOT :onlyErrors OR isError = 1) " +
    "ORDER BY startedAt DESC LIMIT :limit"

/** Every chat: no `conversations` table in it, so a chat being written doesn't run it again. */
const val AUDIT_BROWSE_ALL = "SELECT * FROM audit_log WHERE 1 $AUDIT_BROWSE_FILTERS"

/** One chat, found through the `conversationId` index. */
const val AUDIT_BROWSE_CHAT = "SELECT * FROM audit_log WHERE conversationId = :conversationId $AUDIT_BROWSE_FILTERS"

/** One chat and its helpers: the only browse query that reads `conversations`. */
const val AUDIT_BROWSE_CHAT_AND_HELPERS = "SELECT * FROM audit_log WHERE (conversationId = :conversationId " +
    "OR conversationId IN (SELECT id FROM conversations WHERE parentConversationId = :conversationId)) $AUDIT_BROWSE_FILTERS"

/**
 * The filters of an Activity text search, shared by [AUDIT_SEARCH] and [AUDIT_SEARCH_SCAN]. Neither reads
 * `conversations`: the chats to look in ([chats], a chat and its helpers) and the chats whose title matched
 * ([titleChats]) come in as lists, worked out from their own small queries ([AuditDao.observeTitleMatches],
 * [AuditDao.observeHelperChats]), so writing a chat doesn't run the search again. The text test is the `LIKE` the
 * search has always used (`\` escapes): in [AUDIT_SEARCH] it confirms each row the index found, so the results are
 * exactly what the `LIKE` alone returns.
 */
private const val AUDIT_SEARCH_FILTERS = "AND startedAt >= :since AND startedAt <= :until " +
    "AND (:allChats OR conversationId IN (:chats)) " +
    "AND (:allTools OR toolName IN (:tools)) " +
    "AND (:allDecisions OR (decision IN (:decisions) AND toolName != '$TASK_BUDGET_ENTRY')) " +
    "AND (NOT :onlyErrors OR isError = 1) " +
    "AND (toolName IN (:textTools) OR conversationId IN (:titleChats) " +
    "OR argumentsJson LIKE :pattern ESCAPE '\\' OR resultPreview LIKE :pattern ESCAPE '\\') " +
    "ORDER BY startedAt DESC LIMIT :limit"

/**
 * Activity's text search through the `audit_fts` index: the rows whose arguments or result preview contain the
 * phrase [match] (trigram, so three characters or more), whose tool label matched, or whose chat's title did. Only
 * those rows are read and sorted; the log isn't scanned.
 */
const val AUDIT_SEARCH = "SELECT * FROM audit_log WHERE seq IN (" +
    "SELECT rowid FROM audit_fts WHERE audit_fts MATCH :match " +
    "UNION SELECT seq FROM audit_log WHERE toolName IN (:textTools) " +
    "UNION SELECT seq FROM audit_log WHERE conversationId IN (:titleChats)) $AUDIT_SEARCH_FILTERS"

/** [AUDIT_SEARCH] for text too short for the index (under three characters): the log in time order, filtered. */
const val AUDIT_SEARCH_SCAN = "SELECT * FROM audit_log WHERE 1 $AUDIT_SEARCH_FILTERS"

/**
 * The text search as it was before the index (v20 and earlier), behind [AuditDao.observeFiltered]: `LIKE` over every
 * row, with chat titles and helper chats read from `conversations`. Kept for the rare search whose chat lists are too
 * long to bind, and as the reference the indexed search is tested against (AuditSearchSqlTest).
 */
const val AUDIT_SEARCH_LIKE =
    "SELECT * FROM audit_log WHERE startedAt >= :since AND startedAt <= :until " +
        "AND (:conversationId IS NULL OR conversationId = :conversationId " +
        "OR (:withHelpers AND conversationId IN (SELECT id FROM conversations WHERE parentConversationId = :conversationId))) " +
        "AND (:allTools OR toolName IN (:tools)) " +
        // A task's budget entries carry the user's Continue / Stop as a decision, but aren't approvals.
        "AND (:allDecisions OR (decision IN (:decisions) AND toolName != '$TASK_BUDGET_ENTRY')) " +
        "AND (NOT :onlyErrors OR isError = 1) " +
        "AND (:pattern IS NULL OR toolName IN (:textTools) " +
        "OR argumentsJson LIKE :pattern ESCAPE '\\' OR resultPreview LIKE :pattern ESCAPE '\\' " +
        "OR conversationId IN (SELECT id FROM conversations WHERE title LIKE :pattern ESCAPE '\\')) " +
        "ORDER BY startedAt DESC LIMIT :limit"

@Dao
interface AuditDao {
    /** Forgets a deleted temporary chat's tool calls (docs/design/temporary-chats.md). */
    @Query("DELETE FROM audit_log WHERE conversationId = :conversationId")
    suspend fun deleteForConversation(conversationId: String)

    @Query("SELECT * FROM audit_log ORDER BY startedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<AuditEntity>>

    @Insert
    suspend fun insert(entry: AuditEntity)

    /** The entries of [callIds] in one chat: a call gets its entry once it finished (recovery after a restart). */
    @Query("SELECT * FROM audit_log WHERE conversationId = :conversationId AND callId IN (:callIds)")
    suspend fun forCalls(conversationId: String, callIds: List<String>): List<AuditEntity>

    /** Outcome and timing of every tool call since [since], without arguments or results. Read-only, for analytics. */
    @Query("SELECT conversationId, toolName, decision, isError, startedAt, finishedAt FROM audit_log WHERE startedAt >= :since")
    fun observeStats(since: Long): Flow<List<AuditStatRow>>

    /**
     * A filtered window of the log, newest first, for the Activity screen: the general query, used when
     * there is text to search for. Read-only. Each filter is off when its flag says so: [conversationId]
     * null means every chat, [allTools]/[allDecisions] skip the [tools]/[decisions] lists, and a null
     * [pattern] (a LIKE pattern, `\` escapes) skips the text search, which matches arguments, result
     * previews, chat titles, or [textTools] (tool names whose plain-language label matched). [until] ends
     * the time span; [withHelpers] adds the helper chats [conversationId] started (a task receipt's view).
     * The window grows by raising [limit].
     *
     * It reads `conversations` for titles, so Room runs it again on every write to that table, and it scans the log.
     * Browsing without text uses [observeBrowse], [observeBrowseChat] and [observeBrowseChatAndHelpers]; text search
     * uses [observeSearch] (or [observeSearchScan]). This one is left for the rare search whose title matches are
     * too many to pass as a list.
     */
    @Query(AUDIT_SEARCH_LIKE)
    fun observeFiltered(
        since: Long,
        conversationId: String?,
        allTools: Boolean,
        tools: List<String>,
        allDecisions: Boolean,
        decisions: List<String>,
        onlyErrors: Boolean,
        pattern: String?,
        textTools: List<String>,
        limit: Int,
        until: Long,
        withHelpers: Boolean,
    ): Flow<List<AuditEntity>>

    /**
     * Activity's text search through the index ([AUDIT_SEARCH]). [match] is an FTS5 phrase of three or more
     * characters and [pattern] the same text as a `LIKE` pattern; [chats] (unless [allChats]) are the chats to look
     * in and [titleChats] the chats whose title matched. Reads `audit_log` alone, so only a recorded tool call runs it again.
     */
    @Query(AUDIT_SEARCH)
    fun observeSearch(
        match: String,
        pattern: String,
        textTools: List<String>,
        titleChats: List<String>,
        allChats: Boolean,
        chats: List<String>,
        since: Long,
        until: Long,
        allTools: Boolean,
        tools: List<String>,
        allDecisions: Boolean,
        decisions: List<String>,
        onlyErrors: Boolean,
        limit: Int,
    ): Flow<List<AuditEntity>>

    /** [observeSearch] for text under three characters, which the trigram index can't look up ([AUDIT_SEARCH_SCAN]). */
    @Query(AUDIT_SEARCH_SCAN)
    fun observeSearchScan(
        pattern: String,
        textTools: List<String>,
        titleChats: List<String>,
        allChats: Boolean,
        chats: List<String>,
        since: Long,
        until: Long,
        allTools: Boolean,
        tools: List<String>,
        allDecisions: Boolean,
        decisions: List<String>,
        onlyErrors: Boolean,
        limit: Int,
    ): Flow<List<AuditEntity>>

    /** The chats whose title matches [pattern] (a `LIKE` pattern, `\` escapes), for [observeSearch]. */
    @Query("SELECT id FROM conversations WHERE title LIKE :pattern ESCAPE '\\' ORDER BY id")
    fun observeTitleMatches(pattern: String): Flow<List<String>>

    /** The helper chats [conversationId] started, for [observeSearch] on a task receipt. */
    @Query("SELECT id FROM conversations WHERE parentConversationId = :conversationId ORDER BY id")
    fun observeHelperChats(conversationId: String): Flow<List<String>>

    /**
     * [observeFiltered] with no text to search for, across every chat. It reads only `audit_log`, in
     * `startedAt` order, so it is run again only when a tool call is recorded, not for every chat write.
     */
    @Query(AUDIT_BROWSE_ALL)
    fun observeBrowse(
        since: Long,
        until: Long,
        allTools: Boolean,
        tools: List<String>,
        allDecisions: Boolean,
        decisions: List<String>,
        onlyErrors: Boolean,
        limit: Int,
    ): Flow<List<AuditEntity>>

    /** [observeBrowse] for one chat, through the `conversationId` index. */
    @Query(AUDIT_BROWSE_CHAT)
    fun observeBrowseChat(
        conversationId: String,
        since: Long,
        until: Long,
        allTools: Boolean,
        tools: List<String>,
        allDecisions: Boolean,
        decisions: List<String>,
        onlyErrors: Boolean,
        limit: Int,
    ): Flow<List<AuditEntity>>

    /** [observeBrowseChat] plus the helper chats [conversationId] started (a task receipt's view). */
    @Query(AUDIT_BROWSE_CHAT_AND_HELPERS)
    fun observeBrowseChatAndHelpers(
        conversationId: String,
        since: Long,
        until: Long,
        allTools: Boolean,
        tools: List<String>,
        allDecisions: Boolean,
        decisions: List<String>,
        onlyErrors: Boolean,
        limit: Int,
    ): Flow<List<AuditEntity>>

    /** Every tool name that appears in the log. Read-only; lets filters map categories and labels to names. */
    @Query("SELECT DISTINCT toolName FROM audit_log")
    fun observeToolNames(): Flow<List<String>>

    /**
     * How many calls since [since] (in one chat, or all when null) and how many of them failed. A task's
     * budget entries aren't calls. Read-only.
     */
    @Query(
        "SELECT COUNT(*) AS total, " +
            AUDIT_FAILED +
            "FROM audit_log WHERE startedAt >= :since AND (:conversationId IS NULL OR conversationId = :conversationId) " +
            "AND toolName != '$TASK_BUDGET_ENTRY'",
    )
    fun observeCounts(since: Long, conversationId: String?): Flow<AuditCountRow>

    /** [observeCounts] of each chat with calls since [since], in one query: for totals that leave some chats out. Read-only. */
    @Query(AUDIT_COUNTS_BY_CHAT)
    fun observeCountsByChat(since: Long): Flow<List<AuditChatCountRow>>
}

/** What counts as a failed call: declined and blocked ones didn't run. */
private const val AUDIT_FAILED = "COALESCE(SUM(CASE WHEN isError = 1 AND decision NOT IN ('USER_DENIED', 'POLICY_DENIED', 'REVIEWER_DENIED') THEN 1 ELSE 0 END), 0) AS failed "

/** [AuditDao.observeCountsByChat]'s query. */
const val AUDIT_COUNTS_BY_CHAT = "SELECT conversationId, COUNT(*) AS total, $AUDIT_FAILED" +
    "FROM audit_log WHERE startedAt >= :since AND toolName != '$TASK_BUDGET_ENTRY' GROUP BY conversationId"

/** One chat's totals in a slice of the audit log. Read-only projection. */
data class AuditChatCountRow(val conversationId: String, val total: Int, val failed: Int)

/** Totals for a slice of the audit log. Read-only projection. */
data class AuditCountRow(val total: Int, val failed: Int)

/**
 * The full-text search behind [MessageDao.search]. Every branch of a chat is searched; hidden helper
 * chats are not. A copy made by forking is skipped while the message it was copied from still exists,
 * so a forked conversation is found once, where it was written. Per chat only the newest match is
 * kept (SQLite takes the bare columns of a MAX() aggregate from the row that has the maximum).
 */
const val SEARCH_MESSAGES = "SELECT m.id AS messageId, m.conversationId AS conversationId, m.role AS role, m.createdAt AS createdAt, " +
    "snippet(message_fts, 0, char(57344), char(57345), '…', :tokens) AS snippet " +
    "FROM message_fts JOIN messages AS m ON m.seq = message_fts.rowid " +
    "WHERE message_fts MATCH :match AND m.seq IN (" +
    "SELECT MAX(h.seq) FROM message_fts AS f JOIN messages AS h ON h.seq = f.rowid " +
    "JOIN conversations AS c ON c.id = h.conversationId " +
    "WHERE f.message_fts MATCH :match AND c.hidden = 0 AND h.id NOT IN (:skip) " +
    "AND (h.copiedFrom IS NULL OR NOT EXISTS (SELECT 1 FROM messages AS s WHERE s.id = h.copiedFrom)) " +
    "GROUP BY h.conversationId) " +
    "ORDER BY m.createdAt DESC, m.seq DESC LIMIT :limit"

/** The columns and join [MESSAGE_STATS] and [MESSAGE_STATS_ALL] share. */
private const val MESSAGE_STATS_FROM = "SELECT m.conversationId AS conversationId, m.role AS role, m.createdAt AS createdAt, " +
    "m.usageJson AS usageJson, p.createdAt AS parentCreatedAt, m.providerId AS providerId, m.model AS model, " +
    "m.firstTokenMs AS firstTokenMs, m.totalMs AS totalMs FROM messages AS m LEFT JOIN messages AS p ON p.id = m.parentId"

/**
 * The query behind [MessageDao.observeStats]: each message's timing, usage and (since v9) the model that
 * answered, with its parent's time for older replies' speed. Fork copies are left out.
 *
 * `+m.seq` keeps the order but stops SQLite reading the whole table in seq order to skip a sort: it reads
 * only the window through the createdAt index (v24) and sorts that.
 */
const val MESSAGE_STATS = "$MESSAGE_STATS_FROM WHERE m.createdAt >= :since AND m.copiedFrom IS NULL ORDER BY +m.seq"

/**
 * [MessageDao.observeAllStats]: [MESSAGE_STATS] without a window. Every row is read anyway, so the table is read in
 * seq order (its rowid), with no sort; going through the createdAt index would add a lookup per row and a sort.
 */
const val MESSAGE_STATS_ALL = "$MESSAGE_STATS_FROM WHERE m.copiedFrom IS NULL ORDER BY m.seq"

private const val IMPORTED_PREFIX = dev.locus.core.model.ImportedChats.PREFIX

/**
 * [MessageDao.activeLeaves]: the active leaf as [MessageDao.leaf] picks it, the user's chats only. Imported archives
 * ([dev.locus.core.model.ImportedChats.PREFIX] ids) never ran here, so recovery skips them by id; there can be
 * thousands, and none of their leaves is read.
 */
const val ACTIVE_LEAVES = "SELECT c.id AS conversationId, m.role AS role, m.partsJson AS partsJson FROM conversations AS c " +
    "JOIN messages AS m ON m.conversationId = c.id AND m.id = COALESCE(" +
    "(SELECT x.id FROM messages AS x WHERE x.id = c.activeLeafId AND x.conversationId = c.id), " +
    "(SELECT y.id FROM messages AS y WHERE y.conversationId = c.id ORDER BY y.seq DESC LIMIT 1)) " +
    "WHERE c.hidden = 0 AND substr(c.id, 1, length('$IMPORTED_PREFIX')) <> '$IMPORTED_PREFIX'"

/** A chat's active leaf message, role and parts only (see [MessageDao.activeLeaves]). Read-only projection. */
data class LeafRow(val conversationId: String, val role: String, val partsJson: String)

/** An imported chat's id and last update (see [ConversationDao.importedStamps]). Read-only projection. */
data class ImportedStamp(val id: String, val updatedAt: Long, val pinned: Boolean)

/** A message found by [MessageDao.search]. Read-only projection. */
data class MessageHitRow(val messageId: String, val conversationId: String, val role: String, val createdAt: Long, val snippet: String)

/** A message's place in its chat's tree (see [MessageDao.links]). Read-only projection. */
data class LinkRow(val id: String, val parentId: String?, val activeLeafId: String?)

/** A message with its chat's active leaf (see [MessageDao.tree]). Read-only projection. */
data class TreeRow(@Embedded val message: MessageEntity, val activeLeafId: String?)

/** See [MessageDao.observeVersion]. [maxSeq] is 0 for a chat without messages. Read-only projection. */
data class TranscriptVersion(val count: Int, val maxSeq: Long, val activeLeafId: String?)

/** [MessageDao.usageRows]; the sqlite3 tests run it for real. */
const val MESSAGE_USAGE_ROWS = "SELECT seq, role, usageJson, providerId, model, createdAt, totalMs FROM messages " +
    "WHERE conversationId = :conversationId AND seq > :after AND seq <= :upTo ORDER BY seq"

/** A message's role, usage and timing, without its content (see [MessageDao.usageRows]). Read-only projection. */
data class MessageUsageRow(
    val seq: Long,
    val role: String,
    val usageJson: String?,
    val providerId: String?,
    val model: String?,
    val createdAt: Long,
    val totalMs: Long?,
)

/** A message as the chat screen shows it (see [MessageDao.viewRows]): [MessageEntity] without `rawPayload`, `searchText` and `copiedFrom`. Read-only projection. */
data class MessageViewRow(
    val seq: Long,
    val id: String,
    val conversationId: String,
    val role: String,
    val partsJson: String,
    val createdAt: Long,
    val format: String?,
    val usageJson: String?,
    val parentId: String?,
    val providerId: String?,
    val model: String?,
    val firstTokenMs: Long?,
    val totalMs: Long?,
    val fallbackFrom: String?,
)

/** Task records for receipts (v14). See [TaskRunEntity]. */
@Dao
interface TaskRunDao {
    @Insert
    suspend fun insert(run: TaskRunEntity)

    @Query("UPDATE task_runs SET endedAt = :endedAt, outcome = :outcome, detail = :detail WHERE id = :id")
    suspend fun finish(id: String, endedAt: Long, outcome: String, detail: String?)

    /** A chat's tasks, oldest first. */
    @Query("SELECT * FROM task_runs WHERE conversationId = :conversationId ORDER BY startedAt")
    fun observe(conversationId: String): Flow<List<TaskRunEntity>>

    @Query("SELECT * FROM task_runs WHERE conversationId = :conversationId ORDER BY startedAt")
    suspend fun all(conversationId: String): List<TaskRunEntity>

    /** Tasks never finished: running now, or cut off when the app was killed. */
    @Query(OPEN_TASK_RUNS)
    suspend fun open(): List<TaskRunEntity>

    /** Closes a coding agent's turn [id] with how it ended and the cost the agent reported for it. */
    @Query("UPDATE task_runs SET endedAt = :endedAt, outcome = :outcome, detail = :detail, cost = :cost, currency = :currency WHERE id = :id")
    suspend fun finishTurn(id: String, endedAt: Long, outcome: String, detail: String?, cost: Double?, currency: String?)

    /**
     * What coding agents reported their turns cost since [from], by agent and currency: their own bill, kept apart
     * from Locus's provider spend (docs/design/external-agents.md, "After a turn").
     */
    @Query(AGENT_SPEND)
    fun observeAgentSpend(from: Long): Flow<List<AgentSpendRow>>
}

/** [TaskRunDao.open], through `index_task_runs_endedAt` (v28); the sqlite3 tests run it for real. */
const val OPEN_TASK_RUNS = "SELECT * FROM task_runs WHERE endedAt IS NULL"

/** [TaskRunDao.observeAgentSpend], through `index_task_runs_startedAt` (v28); the sqlite3 tests run it for real. */
const val AGENT_SPEND = "SELECT e.agentId AS agentId, r.currency AS currency, SUM(r.cost) AS cost, COUNT(*) AS turns FROM task_runs r " +
    "JOIN external_agent_chats e ON e.conversationId = r.conversationId " +
    "WHERE r.cost IS NOT NULL AND r.startedAt >= :from GROUP BY e.agentId, r.currency ORDER BY cost DESC"

/** A coding agent's reported cost over a period, in one currency ([TaskRunDao.observeAgentSpend]). */
data class AgentSpendRow(val agentId: String, val currency: String?, val cost: Double, val turns: Int)

/** A helper chat's model request, without content, for its parent's task receipts. Read-only projection. */
data class HelperUsageRow(
    val conversationId: String,
    val parentCallId: String?,
    val agentType: String?,
    val createdAt: Long,
    val usageJson: String?,
    val providerId: String?,
    val model: String?,
    val totalMs: Long?,
)

/**
 * One assistant turn of a chat, on any branch: its id, when it was stored, what it used and who answered.
 * A task's receipt counts the turns written during it on other branches too (Compare models writes two).
 */
data class ReplyUsageRow(
    val id: String,
    val createdAt: Long,
    val usageJson: String?,
    val providerId: String?,
    val model: String?,
    val fallbackFrom: String?,
    val totalMs: Long?,
)

/** What a chat's task receipts read besides its messages: helpers' requests, side requests and the audit log. Read-only. */
@Dao
interface ReceiptDao {
    /** Every assistant turn of the helper chats [parentId] started, with the call that started each. */
    @Query(
        "SELECT m.conversationId AS conversationId, c.parentCallId AS parentCallId, c.agentType AS agentType, m.createdAt AS createdAt, " +
            "m.usageJson AS usageJson, m.providerId AS providerId, m.model AS model, m.totalMs AS totalMs " +
            "FROM messages AS m JOIN conversations AS c ON c.id = m.conversationId " +
            "WHERE c.parentConversationId = :parentId AND m.role = 'ASSISTANT' ORDER BY m.seq",
    )
    fun observeHelperUsage(parentId: String): Flow<List<HelperUsageRow>>

    /** Every assistant turn of [conversationId], on every branch, oldest first; fork copies are left out. */
    @Query(
        "SELECT id, createdAt, usageJson, providerId, model, fallbackFrom, totalMs FROM messages " +
            "WHERE conversationId = :conversationId AND role = 'ASSISTANT' AND copiedFrom IS NULL ORDER BY seq",
    )
    fun observeReplyUsage(conversationId: String): Flow<List<ReplyUsageRow>>

    /** Side requests (compaction, the safety reviewer…) of one chat, oldest first. */
    @Query("SELECT * FROM usage_events WHERE conversationId = :conversationId ORDER BY seq")
    fun observeSideUsage(conversationId: String): Flow<List<UsageEventEntity>>

    /** The audit entries of a chat and of the helpers it started, oldest first. */
    @Query(
        "SELECT * FROM audit_log WHERE conversationId = :conversationId " +
            "OR conversationId IN (SELECT id FROM conversations WHERE parentConversationId = :conversationId) ORDER BY startedAt",
    )
    fun observeAudit(conversationId: String): Flow<List<AuditEntity>>
}

@Dao
interface ProjectDao {
    @Query("SELECT * FROM projects ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ProjectEntity>>

    @Query("SELECT * FROM projects ORDER BY updatedAt DESC")
    suspend fun all(): List<ProjectEntity>

    @Query("SELECT * FROM projects WHERE id = :id")
    fun observe(id: String): Flow<ProjectEntity?>

    @Query("SELECT * FROM projects WHERE id = :id")
    suspend fun get(id: String): ProjectEntity?

    @Upsert
    suspend fun upsert(project: ProjectEntity)

    /** Marks the project as just used: only its time changes, so an edit or a delete meanwhile isn't undone (#567). */
    @Query("UPDATE projects SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touch(id: String, updatedAt: Long)

    @Query("DELETE FROM projects WHERE id = :id")
    suspend fun delete(id: String)
}

/** The events tasks' triggers received (docs/design/event-triggers.md). */
@Dao
interface TriggerEventDao {
    @Insert
    suspend fun insert(event: TriggerEventEntity)

    @Query("SELECT * FROM trigger_events WHERE id = :id")
    suspend fun get(id: String): TriggerEventEntity?

    /** [taskId]'s latest events, newest first. */
    @Query("SELECT * FROM trigger_events WHERE taskId = :taskId ORDER BY receivedAt DESC, id DESC LIMIT :limit")
    fun observeForTask(taskId: String, limit: Int): Flow<List<TriggerEventEntity>>

    /** When [taskId]'s trigger last started a run for a real event (tests don't count), for its rate limit. */
    @Query("SELECT MAX(receivedAt) FROM trigger_events WHERE taskId = :taskId AND decision = 'FIRED'")
    suspend fun lastFiredAt(taskId: String): Long?

    /** Changes what happened to event [id] (a run that found its task busy, or couldn't start). */
    @Query("UPDATE trigger_events SET decision = :decision, detail = :detail WHERE id = :id")
    suspend fun setDecision(id: String, decision: String, detail: String?)

    /** Records event [id]'s run: its chat, and once it ended, how. */
    @Query("UPDATE trigger_events SET conversationId = :conversationId, outcome = :outcome, detail = :detail WHERE id = :id")
    suspend fun setRun(id: String, conversationId: String?, outcome: String?, detail: String?)

    /**
     * Marks [taskId]'s events whose run was started but hasn't begun (no chat yet) as [decision]: the task was
     * turned off and their waiting runs cancelled, so they never will. Returns how many.
     */
    @Query("UPDATE trigger_events SET decision = :decision, detail = :detail WHERE taskId = :taskId AND decision IN ('FIRED', 'TEST') AND conversationId IS NULL")
    suspend fun cancelWaiting(taskId: String, decision: String, detail: String?): Int

    /** Event [conversationId]'s run is in, while that run has no outcome yet. */
    @Query("SELECT * FROM trigger_events WHERE conversationId = :conversationId AND outcome IS NULL LIMIT 1")
    suspend fun openRun(conversationId: String): TriggerEventEntity?

    /** Keeps [taskId]'s newest [keep] events, and every event whose run hasn't ended ([PRUNE_EVENTS]). */
    @Query(PRUNE_EVENTS)
    suspend fun prune(taskId: String, keep: Int)
}

/**
 * Behind [TriggerEventDao.prune]: an event that started a run (FIRED, or a test) and has no outcome yet is kept whatever
 * its age, since its run reads it when it starts (it may wait for a charger or Wi-Fi) and records how it ended on it
 * (#564). Every other event beyond the newest [keep] goes.
 */
const val PRUNE_EVENTS = "DELETE FROM trigger_events WHERE taskId = :taskId " +
    "AND NOT (decision IN ('FIRED', 'TEST') AND outcome IS NULL) AND id NOT IN " +
    "(SELECT id FROM trigger_events WHERE taskId = :taskId ORDER BY receivedAt DESC, id DESC LIMIT :keep)"

/** Needs you's proposals (docs/design/needs-you.md). Every change of state is one guarded statement. */
@Dao
interface ProposalDao {
    @Insert
    suspend fun insert(proposal: ProposalEntity)

    @Query("SELECT * FROM proposals WHERE id = :id")
    suspend fun get(id: String): ProposalEntity?

    /** What Needs you lists: every proposal not dismissed and not settled (done or declined), newest first. */
    @Query("SELECT * FROM proposals WHERE dismissed = 0 AND status NOT IN ('DONE', 'DECLINED') ORDER BY createdAt DESC, id DESC")
    fun observeOpen(): Flow<List<ProposalEntity>>

    /**
     * A proposal still waiting with exactly this call, from this chat or from another run of the same task (each
     * run of a task has a chat of its own): the run asked twice, or the task asks every run for what still waits.
     */
    @Query(
        "SELECT id FROM proposals WHERE (conversationId = :conversationId OR (:taskId IS NOT NULL AND taskId = :taskId)) " +
            "AND toolName = :toolName AND argumentsJson = :argumentsJson AND status = 'PENDING' AND expiresAt > :now LIMIT 1",
    )
    suspend fun pendingDuplicate(conversationId: String, taskId: String?, toolName: String, argumentsJson: String, now: Long): String?

    /**
     * Deletes proposals made before [before], long past their expiry, except one running now; returns how many. Done
     * and declined ones are long off the list; failed, interrupted, restored and expired ones would otherwise stay
     * on it until dismissed.
     */
    @Query("DELETE FROM proposals WHERE createdAt < :before AND status != 'RUNNING'")
    suspend fun pruneSettled(before: Long): Int

    /** How many wait now (not expired). */
    @Query("SELECT COUNT(*) FROM proposals WHERE status = 'PENDING' AND expiresAt > :now")
    suspend fun pendingCount(now: Long): Int

    /** See [CLAIM_PROPOSAL]. 1 when this caller may run it, 0 when it isn't waiting any more (run, declined, expired). */
    @Query(CLAIM_PROPOSAL)
    suspend fun claim(id: String, now: Long): Int

    /** Records how a claimed proposal went; only while it's RUNNING. */
    @Query("UPDATE proposals SET status = :status, outcome = :outcome WHERE id = :id AND status = 'RUNNING'")
    suspend fun finish(id: String, status: String, outcome: String?): Int

    /** Declines a waiting one (expired or not: it never runs either way). */
    @Query("UPDATE proposals SET status = 'DECLINED', decidedAt = :now WHERE id = :id AND status = 'PENDING'")
    suspend fun decline(id: String, now: Long): Int

    @Query("UPDATE proposals SET dismissed = 1 WHERE id = :id")
    suspend fun dismiss(id: String): Int

    /** A process that died while running one: it may or may not have run, so it is never run again. */
    @Query("UPDATE proposals SET status = 'INTERRUPTED', outcome = :outcome WHERE status = 'RUNNING'")
    suspend fun interruptRunning(outcome: String): Int
}

/**
 * Behind [ProposalDao.claim]: one statement, so two taps (or a tap and a notification) can't both run it. It
 * succeeds only for a proposal still waiting and not past its expiry.
 */
const val CLAIM_PROPOSAL = "UPDATE proposals SET status = 'RUNNING', decidedAt = :now WHERE id = :id AND status = 'PENDING' AND expiresAt > :now"

/** Run on a restored database before it's swapped in: a proposal from a backup can be seen but never run. */
const val RETIRE_RESTORED_PROPOSALS = "UPDATE proposals SET status = 'STALE' WHERE status IN ('PENDING', 'RUNNING')"
