package dev.locus.core.data.backup

/** What a backup without keys does with one TEXT column of the database snapshot ([SnapshotColumns]). */
internal sealed interface ColumnRule {
    /** Free text, or JSON in text: [BackupText.text]. */
    data object Text : ColumnRule

    /** JSON Locus wrote and reads back: [BackupText.own], its keys and structural values kept. */
    data object Own : ColumnRule

    /** A call's arguments: [BackupText.arguments]. */
    data object Arguments : ColumnRule

    /** A unified diff, cleaned line by line so its lines stay where they are ([DiffText]). */
    data object Diff : ColumnRule

    /** `messages.partsJson`: decoded to its parts and each part's text cleaned ([BackupParts]). */
    data object Parts : ColumnRule

    /** `messages.rawPayload`: replayed verbatim, so never edited; dropped or without thinking ([RawPayloads]). */
    data object Payload : ColumnRule

    /** Not cleaned: ids, names, states and the like, which hold no free text. */
    data class Kept(val reason: String) : ColumnRule

    /** A search index's column: rebuilt from its table's cleaned rows. */
    data class Index(val reason: String) : ColumnRule
}

/**
 * Every TEXT column of the database, cleaned or kept with a reason (#847). `SnapshotColumnsTest` reads the newest
 * exported Room schema and fails for a column that isn't listed here, so a new one can't be forgotten.
 */
internal object SnapshotColumns {
    private val id = ColumnRule.Kept("an id")
    private val name = ColumnRule.Kept("a model, provider or tool name")
    private val state = ColumnRule.Kept("a state, outcome or enum name")
    private val path = ColumnRule.Kept("a path Locus finds a file by")
    private val text = ColumnRule.Text

    val TABLES: Map<String, Map<String, ColumnRule>> = mapOf(
        "conversations" to mapOf(
            "id" to id, "title" to text, "providerId" to id, "systemPrompt" to text, "modelOverride" to name, "effort" to state,
            "disabledTools" to ColumnRule.Kept("tool group and connector keys"), "parentConversationId" to id, "parentCallId" to id,
            "agentType" to ColumnRule.Kept("a helper profile's name"), "agentStatus" to state, "activeLeafId" to id,
            "mcpFirst" to ColumnRule.Kept("integration ids"), "projectId" to id, "projectMemory" to state,
            "toolDiscovery" to ColumnRule.Kept("a version name"), "runOfTaskId" to id,
        ),
        "messages" to mapOf(
            "id" to id, "conversationId" to id, "role" to state, "partsJson" to ColumnRule.Parts, "format" to state,
            "rawPayload" to ColumnRule.Payload, "usageJson" to ColumnRule.Kept("token counts"), "parentId" to id, "copiedFrom" to id,
            "searchText" to text, "providerId" to id, "model" to name, "fallbackFrom" to name,
        ),
        "message_fts" to mapOf("searchText" to ColumnRule.Index("rebuilt from messages.searchText")),
        "audit_log" to mapOf(
            "id" to id, "conversationId" to id, "callId" to id, "toolName" to name, "argumentsJson" to ColumnRule.Arguments,
            "decision" to state, "resultPreview" to text,
        ),
        "audit_fts" to mapOf(
            "argumentsJson" to ColumnRule.Index("rebuilt from audit_log"),
            "resultPreview" to ColumnRule.Index("rebuilt from audit_log"),
        ),
        "scheduled_tasks" to mapOf(
            "id" to id, "title" to text, "prompt" to text, "lastConversationId" to id, "lastSummary" to text, "lastOutcome" to state,
            "runWorkId" to id, "runConversationId" to id, "triggerJson" to ColumnRule.Own, "triggerStateJson" to ColumnRule.Own, "notifyMode" to state,
        ),
        "usage_events" to mapOf(
            "conversationId" to id, "source" to state, "providerId" to id, "model" to name, "usageJson" to ColumnRule.Kept("token counts"),
        ),
        "file_changes" to mapOf(
            "conversationId" to id, "turnId" to id, "path" to path, "callId" to id, "toolName" to name, "beforeTrashId" to id,
            "afterSha256" to ColumnRule.Kept("a file's hash; cleared when its diff changes"), "diff" to ColumnRule.Diff,
        ),
        "task_runs" to mapOf(
            "id" to id, "conversationId" to id, "outcome" to state, "detail" to text, "turnKey" to id, "currency" to ColumnRule.Kept("a currency code"),
        ),
        "projects" to mapOf(
            "id" to id, "name" to text, "folder" to path, "providerId" to id, "model" to name, "helperProviderId" to id,
            "helperModel" to name, "memoryScope" to state,
        ),
        "trigger_events" to mapOf(
            "id" to id, "taskId" to id, "source" to state, "title" to text, "payload" to text, "decision" to state, "detail" to text,
            "conversationId" to id, "outcome" to state,
        ),
        "proposals" to mapOf(
            "id" to id, "conversationId" to id, "taskId" to id, "source" to text, "callId" to id, "toolName" to name,
            "argumentsJson" to ColumnRule.Arguments, "summary" to text, "reason" to text, "flags" to state,
            "taintSources" to ColumnRule.Kept("tool names"), "previewJson" to ColumnRule.Own, "status" to state, "outcome" to text,
        ),
        "external_agent_chats" to mapOf(
            "conversationId" to id, "agentId" to id, "hostId" to id, "cwd" to path, "acpSessionId" to id, "transcript" to ColumnRule.Own,
        ),
        "reach_me_outbox" to mapOf(
            "id" to id, "taskId" to id, "conversationId" to id, "channel" to state, "title" to text, "body" to text, "state" to state,
            "lastError" to text,
        ),
    )

    /** A column set to NULL when another of its row changes: a hash of the text as it was would let a short key be guessed. */
    val CLEARED_WITH: Map<String, Pair<String, String>> = mapOf("file_changes" to ("diff" to "afterSha256"))

    /** The search indexes, by the table their text comes from. */
    val INDEXES: Map<String, String> = mapOf("messages" to "message_fts", "audit_log" to "audit_fts")

    /** The columns of [table] that are cleaned. */
    fun cleaned(table: String): List<String> =
        TABLES[table].orEmpty().filterValues { it !is ColumnRule.Kept && it !is ColumnRule.Index }.keys.toList()
}
