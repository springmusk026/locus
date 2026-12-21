package dev.locus.core.database

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Fts5
import androidx.room3.FtsOptions
import androidx.room3.Index
import androidx.room3.PrimaryKey

@Entity(tableName = "conversations", indices = [Index("parentConversationId"), Index("parentCallId"), Index("runOfTaskId")])
data class ConversationEntity(
    @PrimaryKey val id: String,
    val title: String,
    val providerId: String?,
    val systemPrompt: String,
    val createdAt: Long,
    val updatedAt: Long,
    /** Pinned chats stay at the top of the home list. */
    @ColumnInfo(defaultValue = "0") val pinned: Boolean = false,
    /** Model id used instead of the provider's default for this chat (v5). */
    @ColumnInfo(defaultValue = "NULL") val modelOverride: String? = null,
    /** Effort level name (Effort enum) for this chat; null follows the provider (v5). */
    @ColumnInfo(defaultValue = "NULL") val effort: String? = null,
    /** Plan mode on for this chat (v5). */
    @ColumnInfo(defaultValue = "0") val planMode: Boolean = false,
    /** Tool groups and connectors switched off for this chat, newline-separated keys (v5). */
    @ColumnInfo(defaultValue = "") val disabledTools: String = "",
    /** A helper (sub-agent) chat: the chat that started it (v6). */
    @ColumnInfo(defaultValue = "NULL") val parentConversationId: String? = null,
    /** A helper chat: the parent's agent_spawn call (v6). */
    @ColumnInfo(defaultValue = "NULL") val parentCallId: String? = null,
    /** A helper chat: its profile, e.g. "researcher" (v6). */
    @ColumnInfo(defaultValue = "NULL") val agentType: String? = null,
    /** A helper chat: SubagentStatus wire name (v6). */
    @ColumnInfo(defaultValue = "NULL") val agentStatus: String? = null,
    /** Left out of the chat list, search and history (helper chats) (v6). */
    @ColumnInfo(defaultValue = "0") val hidden: Boolean = false,
    /** The last message of the branch shown and continued; null means the newest message (v7). */
    @ColumnInfo(defaultValue = "NULL") val activeLeafId: String? = null,
    /** Built-in integrations this chat reaches through their MCP servers, newline-separated ids, fixed at creation (v10). */
    @ColumnInfo(defaultValue = "") val mcpFirst: String = "",
    /**
     * The project this chat belongs to (v15). A plain column, not a foreign key: deleting a project
     * moves its chats out of it instead of deleting them.
     */
    @ColumnInfo(defaultValue = "NULL") val projectId: String? = null,
    /** The memory scope (MemoryScope name) the chat started with, frozen like its prompt (v15). */
    @ColumnInfo(defaultValue = "NULL") val projectMemory: String? = null,
    /** Tool discovery's core-set version ("v1"), fixed at creation; null declares every tool, as before (v17). */
    @ColumnInfo(defaultValue = "NULL") val toolDiscovery: String? = null,
    /**
     * A chat that declares no tools, because its model can't use them (v18): set while the chat is
     * empty, from the model it will start on, and fixed once its first message is sent.
     */
    @ColumnInfo(defaultValue = "0") val chatOnly: Boolean = false,
    /**
     * A scheduled or event-triggered run's chat (v25): the task whose run made it, so the task's retention
     * ([ScheduledTaskEntity.keepRuns]) can delete old ones (docs/design/scheduled-runs.md, "Run chats"). A plain
     * column, not a foreign key: a deleted task's run chats stay. Cleared (the chat is the user's own from then
     * on, never deleted automatically) when the user sends in it, pins, renames or locks it.
     */
    @ColumnInfo(defaultValue = "NULL") val runOfTaskId: String? = null,
)

/**
 * A project (v15): chats with their own workspace folder, default models and memory scope. Its
 * instructions and memory are files in agent-home; its permissions are in the sealed settings.
 * See docs/design/projects.md.
 */
@Entity(tableName = "projects")
data class ProjectEntity(
    @PrimaryKey val id: String,
    val name: String,
    /** Workspace-relative folder; fixed at creation. */
    val folder: String,
    val providerId: String?,
    val model: String?,
    val helperProviderId: String?,
    val helperModel: String?,
    /** MemoryScope name for new chats. */
    val memoryScope: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * Append-only. [seq] gives a total order that survives equal timestamps. Messages form a tree through
 * [parentId] (branches from regenerating or editing); the chat shows one path through it.
 */
@Entity(
    tableName = "messages",
    foreignKeys = [ForeignKey(ConversationEntity::class, ["id"], ["conversationId"], onDelete = ForeignKey.CASCADE)],
    // createdAt (v24): the usage widget and Insights read a window of recent messages (MESSAGE_STATS) on every
    // write; without it each read scanned the whole table, past every rawPayload.
    indices = [Index("conversationId"), Index("id", unique = true), Index("createdAt")],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val id: String,
    val conversationId: String,
    val role: String,
    val partsJson: String,
    val createdAt: Long,
    val format: String?,
    val rawPayload: String?,
    /** JSON TokenUsage for assistant turns. */
    @ColumnInfo(defaultValue = "NULL") val usageJson: String? = null,
    /** The message this one follows; null for a chat's first message (v7, backfilled linearly). */
    @ColumnInfo(defaultValue = "NULL") val parentId: String? = null,
    /** For a copy made by forking a chat: the source message's id, so its usage isn't counted twice (v7). */
    @ColumnInfo(defaultValue = "NULL") val copiedFrom: String? = null,
    /**
     * What a person would search for in this message, as plain text: the user's typed text and the
     * names of files they attached, or the assistant's reply. Null for tool results and for messages
     * with nothing to find. Derived from the parts when the row is written; indexed by [MessageFtsEntity] (v8).
     */
    @ColumnInfo(defaultValue = "NULL") val searchText: String? = null,
    /** Assistant turns: the provider config that answered (v9). Null for other roles and older turns. */
    @ColumnInfo(defaultValue = "NULL") val providerId: String? = null,
    /** Assistant turns: the model id that answered (v9). */
    @ColumnInfo(defaultValue = "NULL") val model: String? = null,
    /** Assistant turns: ms from sending the request to the first streamed output (v9). */
    @ColumnInfo(defaultValue = "NULL") val firstTokenMs: Long? = null,
    /** Assistant turns: ms from sending the request to the finished turn (v9). */
    @ColumnInfo(defaultValue = "NULL") val totalMs: Long? = null,
    /** Assistant turns answered by a backup model: the chat's own model it stood in for (v11). */
    @ColumnInfo(defaultValue = "NULL") val fallbackFrom: String? = null,
)

/**
 * The full-text index over [MessageEntity.searchText] (v8). An FTS5 table with external content: it
 * stores only the index, reads the text from `messages`, and its rowid is the message's [MessageEntity.seq].
 * Room creates the triggers that keep it in step with `messages`.
 */
@Fts5(
    contentEntity = MessageEntity::class,
    contentRowId = "seq",
    tokenizer = FtsOptions.TOKENIZER_UNICODE61,
    tokenizerArgs = ["remove_diacritics", "2"],
)
@Entity(tableName = "message_fts")
data class MessageFtsEntity(
    @PrimaryKey @ColumnInfo(name = "rowid") val rowid: Long,
    val searchText: String?,
)

/**
 * A model request that isn't stored as a message (v9): a chat title, follow-up suggestions, a
 * compaction summary, a safety review, a reflection, or another helper-model job. Counts and timing
 * only, never content. Deleted with its chat; [conversationId] is null for requests outside a chat
 * (e.g. onboarding).
 */
@Entity(
    tableName = "usage_events",
    foreignKeys = [ForeignKey(ConversationEntity::class, ["id"], ["conversationId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("conversationId"), Index("createdAt")],
)
data class UsageEventEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val conversationId: String?,
    /** `UsageSource.wire`: "title", "suggestions", "compaction", "reviewer", "reflection", "side_question" or "other". */
    val source: String,
    val createdAt: Long,
    val providerId: String?,
    val model: String?,
    /** JSON TokenUsage, as on messages; null when the provider reported none. */
    val usageJson: String?,
    val totalMs: Long?,
)

/** A prompt the agent runs on a schedule, read-only, notifying the user with the result. */
@Entity(tableName = "scheduled_tasks")
data class ScheduledTaskEntity(
    @PrimaryKey val id: String,
    val title: String,
    val prompt: String,
    val intervalMinutes: Long,
    val enabled: Boolean,
    val createdAt: Long,
    val lastRunAt: Long?,
    val lastConversationId: String?,
    val lastSummary: String?,
    /** [dev.locus.core.model.TaskRunOutcome] name of the last run; null before the first. */
    val lastOutcome: String? = null,
    /**
     * The per-run idempotency marker: set just before a run sends its prompt, cleared when the worker
     * returns. A worker that finds it set for its own work id is a retry of a run that already sent
     * the prompt (Android stopped it, or the process died), and never sends it again.
     */
    val runWorkId: String? = null,
    /** The chat the marked run writes to. */
    val runConversationId: String? = null,
    /** When the marked run started (wall clock); a marker older than the run limit is stale. */
    val runStartedAt: Long? = null,
    /**
     * Run conditions (v16), WorkManager constraints: only while charging, only on an unmetered network,
     * only while the battery isn't low. Tasks from before default to none of them, as they were scheduled.
     */
    @ColumnInfo(defaultValue = "0") val requiresCharging: Boolean = false,
    @ColumnInfo(defaultValue = "0") val unmeteredOnly: Boolean = false,
    @ColumnInfo(defaultValue = "0") val batteryNotLow: Boolean = false,
    /**
     * What starts the task when events do instead of a schedule (v19): `TaskTrigger` as JSON. Null for a
     * task on a schedule, which every task from before is (docs/design/event-triggers.md).
     */
    val triggerJson: String? = null,
    /** Where the trigger's source stands (v19): its cursor and how the last check went, as JSON. Never holds a secret. */
    val triggerStateJson: String? = null,
    /**
     * The [lastRunAt] the user has seen in Needs you (v20): a later run's result is unread until they open or
     * dismiss it. The migration sets it to [lastRunAt], so results from before aren't all new at once.
     */
    val lastSeenRunAt: Long? = null,
    /**
     * How many of its run chats the task keeps (v25): the newest ones the user never touched; 0 keeps all
     * (docs/design/scheduled-runs.md, "Run chats"). Tasks from before keep 50.
     */
    @ColumnInfo(defaultValue = "50") val keepRuns: Int = dev.locus.core.model.ScheduledTask.KEEP_RUNS_DEFAULT,
    /** When a finished run notifies (v26): a `TaskNotify` name. Tasks from before notify always. */
    @ColumnInfo(defaultValue = "ALWAYS") val notifyMode: String = "ALWAYS",
    /** The last run finished and said it had no news (v26). */
    @ColumnInfo(defaultValue = "0") val lastNoNews: Boolean = false,
)

/**
 * A call an unattended (scheduled or event-triggered) run proposed instead of making it (v20), waiting in Needs you
 * for the user to approve or decline (docs/design/needs-you.md). [status] moves PENDING → RUNNING → DONE or FAILED
 * on approval (RUNNING is claimed in one statement, so a double tap runs it once; one left RUNNING by a dead process
 * becomes INTERRUPTED, never run again), PENDING → DECLINED, and PENDING → STALE when a restore brings it back from a
 * backup. Past [expiresAt] a PENDING one shows as expired and can't run. Goes with its chat.
 */
@Entity(
    tableName = "proposals",
    foreignKeys = [ForeignKey(ConversationEntity::class, ["id"], ["conversationId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("conversationId"), Index("status")],
)
data class ProposalEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    /** The task whose run proposed it; a plain column, so deleting the task keeps what it proposed. */
    val taskId: String?,
    /** The task's title when it was proposed, for the card. */
    val source: String,
    val callId: String,
    val toolName: String,
    val argumentsJson: String,
    /** The tool's one line (`Tool.describe`), for the card and the notification. */
    val summary: String,
    /** Why it needs the user beyond its tool's own setting, as the approval card would say it. */
    val reason: String?,
    /** `ApprovalFlag` names, newline-separated. */
    val flags: String,
    /** The tools whose outside content the run had read, newline-separated. */
    val taintSources: String,
    /** `ApprovalPreview` rows as JSON; null when the tool has none. */
    val previewJson: String?,
    val createdAt: Long,
    val expiresAt: Long,
    /** `ProposalStatus` name. */
    val status: String,
    val decidedAt: Long? = null,
    /** How it went once run (or why it didn't), shortened. */
    val outcome: String? = null,
    /** The user cleared it from Needs you (an expired, failed or interrupted one). */
    @ColumnInfo(defaultValue = "0") val dismissed: Boolean = false,
)

/**
 * One event a task's trigger received (v19): what it was, whether it started a run and why not, and
 * how that run ended. [payload] is the event's text as it reached Locus (untrusted: it goes to the model
 * only inside markers, docs/design/event-triggers.md); a task keeps its latest events, and they go with it.
 */
@Entity(
    tableName = "trigger_events",
    foreignKeys = [ForeignKey(ScheduledTaskEntity::class, ["id"], ["taskId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("taskId", "receivedAt")],
)
data class TriggerEventEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    /** `TriggerSource` name. */
    val source: String,
    val receivedAt: Long,
    /** A short line for the history ("ntfy: Backup failed"). */
    val title: String,
    /** The event's text, for its run. */
    val payload: String,
    /** `TriggerDecision` name. */
    val decision: String,
    val detail: String? = null,
    val conversationId: String? = null,
    /** `TaskRunOutcome` name, once its run ended. */
    val outcome: String? = null,
)

/**
 * One tool call, as the Activity screen shows it. [seq] (v21) is the row's stable number: the rowid [AuditFtsEntity]
 * points at. It is an explicit INTEGER PRIMARY KEY because "VACUUM may change the ROWIDs of entries in any tables
 * that do not have an explicit INTEGER PRIMARY KEY" (sqlite.org/lang_vacuum.html), and a backup is a `VACUUM INTO`.
 * [id] stays unique, as it was as the primary key.
 */
@Entity(
    tableName = "audit_log",
    indices = [Index("conversationId"), Index("startedAt"), Index("id", unique = true), Index("toolName")],
)
data class AuditEntity(
    val id: String,
    val conversationId: String,
    val callId: String,
    val toolName: String,
    val argumentsJson: String,
    val decision: String,
    val resultPreview: String,
    val isError: Boolean,
    val startedAt: Long,
    val finishedAt: Long,
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
)

/**
 * The text index behind Activity's search (v21): an FTS5 table with external content over [AuditEntity.argumentsJson]
 * and [AuditEntity.resultPreview]. It stores only the index, reads the text from `audit_log`, and its rowid is
 * [AuditEntity.seq]; Room creates the triggers that keep it in step. The `trigram` tokenizer indexes every run of three
 * characters, so a quoted phrase matches any substring of three or more characters, in any script (CJK included), as
 * `LIKE '%…%'` does. See docs/design/search.md, "Activity's queries".
 */
@Fts5(
    contentEntity = AuditEntity::class,
    contentRowId = "seq",
    tokenizer = FtsOptions.TOKENIZER_TRIGRAM,
)
@Entity(tableName = "audit_fts")
data class AuditFtsEntity(
    @PrimaryKey @ColumnInfo(name = "rowid") val rowid: Long,
    val argumentsJson: String,
    val resultPreview: String,
)

/**
 * One task (a user message and everything it set off) for its receipt (v14): when it ran and how it
 * ended. Everything else on the receipt is computed from the other tables. [endedAt] and [outcome]
 * stay null while it runs; one still open at startup was cut off and is marked interrupted. Goes with
 * its chat. UI only: never sent to a model. See docs/design/task-receipt.md.
 */
@Entity(
    tableName = "task_runs",
    foreignKeys = [ForeignKey(ConversationEntity::class, ["id"], ["conversationId"], onDelete = ForeignKey.CASCADE)],
    // endedAt and startedAt (v28): TaskRunDao.open (at start) and observeAgentSpend (since a time) read through them
    // instead of scanning every run.
    indices = [Index("conversationId"), Index("endedAt"), Index("startedAt")],
)
data class TaskRunEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val startedAt: Long,
    val endedAt: Long? = null,
    /** `TaskOutcome.wire`. */
    val outcome: String? = null,
    /** Why it failed or stopped, when there's more to say. */
    val detail: String? = null,
    /**
     * A coding agent's turn (v23, docs/design/external-agents.md, "After a turn"): the key of the user's message it
     * answered in the chat's transcript. Null for Locus's own tasks.
     */
    val turnKey: String? = null,
    /** What the coding agent said the turn cost (the change in its session's reported cost), in [currency]; null when it didn't say. */
    val cost: Double? = null,
    val currency: String? = null,
)
