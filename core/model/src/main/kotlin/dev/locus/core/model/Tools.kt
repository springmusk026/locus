package dev.locus.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** What a tool can do, which decides its default approval policy. */
enum class ToolRisk { READ, WRITE, NETWORK, EXECUTE }

/**
 * Where a tool's work goes when it runs, besides the chat's own model: what the permission profiles
 * (Careful, Autonomous) go by, together with [ToolRisk]. A tool that only reads can still reach out (reading
 * mail over IMAP), so the risk alone doesn't say.
 */
enum class ToolReach {
    /** Stays on this phone: the workspace, memory, chats, Linux on the phone, other apps it hands things to. */
    PHONE,

    /** Contacts a website or an online service (mail, an MCP server, an API). */
    INTERNET,

    /** Connects to one of the user's own machines over SSH. */
    MACHINE,
}

@Serializable
enum class ToolPolicy { ALLOW, ASK, DENY }

fun ToolRisk.defaultPolicy(): ToolPolicy = when (this) {
    ToolRisk.READ -> ToolPolicy.ALLOW
    ToolRisk.WRITE, ToolRisk.NETWORK, ToolRisk.EXECUTE -> ToolPolicy.ASK
}

data class ToolSpec(
    val name: String,
    val description: String,
    /** JSON Schema for the arguments object. */
    val inputSchema: JsonObject,
    /**
     * The chat was created with strict tool definitions (tool discovery v3), so adapters may send this tool with
     * the provider's strict mode where its schema fits (`StrictTools` in core/llm). Fixed per chat, like the
     * tool list: an older chat's tools are never sent differently.
     */
    val strict: Boolean = false,
)

/**
 * How a tool call was let through or stopped; recorded in the audit log (stored by name, so values
 * may be added but never renamed). The REVIEWER_ ones are the AI safety reviewer's own decisions.
 */
enum class ApprovalDecision {
    AUTO_ALLOWED, USER_APPROVED, USER_DENIED, POLICY_DENIED, INVALID_INPUT, REVIEWER_ALLOWED, REVIEWER_DENIED,

    /** Ran without asking because of the user's earlier "Allow for this chat" or "Always allow" (docs/design/remembered-approvals.md). */
    REMEMBERED_ALLOWED,

    /**
     * Not run: an unattended (scheduled or event-triggered) run recorded the call as a proposal for the user to
     * approve later in Needs you (docs/design/needs-you.md).
     */
    PROPOSED,
}

/** Which tool calls the AI safety reviewer looks at before they run (Settings → Permissions). */
@Serializable
enum class ReviewerMode {
    /** No reviewer: calls set to Ask always ask the user. */
    OFF,

    /** Only calls that would ask the user; the reviewer may run them, block them, or pass them on to the user. */
    REVIEW_ASKS,

    /** As [REVIEW_ASKS], plus allowed calls that change something; a reviewer that doesn't allow one sends it to the user. */
    REVIEW_ALL_BUT_READS,

    /**
     * The agent works without the user (docs/design/auto-mode.md): ordinary work runs, the reviewer blocks what would do
     * real harm, and only payments, saved logins and tools the user set to Ask themselves still ask.
     */
    AUTO,
}

/**
 * What the safety reviewer said about one call, kept in the audit log as the first line of
 * [AuditEntry.resultPreview] so no database change is needed. [fallback] says why the user was asked
 * without (or despite) a verdict: the reviewer was unavailable, the action reaches outside, and so on.
 */
@Serializable
data class ReviewAudit(
    val model: String = "",
    /** "allow", "deny" or "ask"; null when there was no usable verdict. */
    val verdict: String? = null,
    val reason: String = "",
    val latencyMs: Long = 0,
    val fallback: String? = null,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    /** The user ran the call anyway after the reviewer blocked it. */
    val overridden: Boolean = false,
) {
    /** Prepends this record to an audit preview. */
    fun prefix(preview: String): String = PREFIX + json.encodeToString(serializer(), this) + "\n" + preview

    companion object {
        /** [verdict] when the reviewer said no. */
        const val DENY = "deny"
        private const val PREFIX = "[reviewer] "
        private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; explicitNulls = false }

        /** The record at the start of [preview] and the preview without it; null record when there is none. */
        fun split(preview: String): Pair<ReviewAudit?, String> {
            if (!preview.startsWith(PREFIX)) return null to preview
            val end = preview.indexOf('\n').let { if (it < 0) preview.length else it }
            val audit = runCatching { json.decodeFromString(serializer(), preview.substring(PREFIX.length, end)) }.getOrNull()
                ?: return null to preview
            return audit to preview.substring((end + 1).coerceAtMost(preview.length))
        }
    }
}

data class AuditEntry(
    val id: String,
    val conversationId: String,
    val callId: String,
    val toolName: String,
    val argumentsJson: String,
    val decision: ApprovalDecision,
    val resultPreview: String,
    val isError: Boolean,
    val startedAt: Long,
    val finishedAt: Long,
)

/** A prompt the agent runs on a schedule in read-only mode, notifying the user with the result. */
data class ScheduledTask(
    val id: String,
    val title: String,
    val prompt: String,
    val intervalMinutes: Long,
    val enabled: Boolean,
    val lastRunAt: Long?,
    val lastSummary: String?,
    /** How the last run ended; null before the first run (and for runs recorded before this existed, which finished). */
    val lastOutcome: TaskRunOutcome? = null,
    /** When it may run: charging, unmetered network, battery not low (WorkManager constraints). */
    val conditions: TaskConditions = TaskConditions.LEGACY,
    /** The chat the last run happened in, for "Open last run"; null before the first run. */
    val lastConversationId: String? = null,
    /** What starts it when it isn't on a schedule (docs/design/event-triggers.md); null for a schedule. */
    val trigger: TaskTrigger? = null,
    /** How the trigger's source last answered. */
    val triggerHealth: TriggerHealth = TriggerHealth.WAITING,
    /** What the last check said when it didn't work ("Calendar permission is off"). */
    val triggerMessage: String? = null,
    /** When the trigger's source was last checked. */
    val triggerCheckedAt: Long? = null,
    /** An ntfy topic's saved access token waits until the user has checked the task and saved it, after a restore. */
    val tokenUnconfirmed: Boolean = false,
    /** The [lastRunAt] the user has seen in Needs you; a later run's result is unread (docs/design/needs-you.md). */
    val lastSeenRunAt: Long? = null,
    /**
     * How many of its run chats it keeps: the newest ones the user never touched; 0 keeps all
     * (docs/design/scheduled-runs.md, "Run chats").
     */
    val keepRuns: Int = KEEP_RUNS_DEFAULT,
    /** When a finished run notifies (docs/design/scheduled-runs.md, "Notify"). Tasks from before notify always. */
    val notify: TaskNotify = TaskNotify.ALWAYS,
    /** The last run finished and said it had no news: Tasks shows "No news", and Needs you doesn't list it as unread. */
    val lastNoNews: Boolean = false,
) {
    /** Whether events start it, rather than a schedule. */
    val eventTriggered: Boolean get() = trigger != null

    /** Its latest run's result hasn't been opened or dismissed in Needs you yet. */
    val resultUnread: Boolean get() = lastRunAt != null && lastConversationId != null && (lastSeenRunAt == null || lastSeenRunAt < lastRunAt)

    companion object {
        /** [keepRuns] for a new task. */
        const val KEEP_RUNS_DEFAULT = 50
    }
}

/** When a finished scheduled or event run notifies the user. Stored by name. Failures, stops and proposals always notify. */
enum class TaskNotify {
    /** After every run. */
    ALWAYS,

    /** Unless the run said it had no news. */
    NEWS,

    /** Never for a finished run; its result waits in Tasks. */
    PROBLEMS,
    ;

    companion object {
        /** The mode stored as [name]; [ALWAYS] for null or a name this version doesn't know (unknown means notify). */
        fun parse(name: String?): TaskNotify = entries.firstOrNull { it.name == name } ?: ALWAYS
    }
}

/** How a scheduled task's run ended, shown in Tasks ("Last run failed"). Stored by name. */
enum class TaskRunOutcome {
    /** Finished with an answer. */
    DONE,

    /** The agent hit an error (no provider, a refused request, ...). */
    FAILED,

    /** Android stopped it (time limit, quota, network lost), or it ran past Locus's own time budget. */
    STOPPED,
}
