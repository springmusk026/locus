package dev.locus.core.agent

import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.CommandCalls
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.Role
import dev.locus.core.model.TaskRecord
import dev.locus.core.model.ToolPairs
import dev.locus.core.model.Verification
import dev.locus.core.model.WorkflowCheck

/**
 * A task receipt's checks with [StaleChecks] applied: each kind's last passing run marked out of date when files
 * changed after it ([ReceiptCheck.outdatedBy]), or as maybe so when a later command's changes can't be seen.
 */
internal object ReceiptStaleness {
    /** Paths a receipt keeps per run; [ReceiptCheck.outdatedCount] counts them all. */
    private const val KEPT = 5

    /**
     * [checks] (the task's runs, in order) marked from the task's part of [path], its tool [results], the [audit] log
     * (where a run's start is) and [log]: the chat's tracked changes, with the turns of the task that have none filled
     * in from their file tool calls ([TranscriptEdits]), so a turn whose rows were pruned still counts. Turns are read
     * from the whole [path]: a task that goes on after a parked approval or Continue starts inside one. A change or an
     * undo after the [record] ended doesn't count: the receipt is about the task. [elsewhere]: what the task's helpers and
     * project rules ran, for their own checks and for what they did after one of the chat's.
     */
    fun mark(
        checks: List<ReceiptCheck>,
        path: List<Message>,
        results: Map<String, Part.ToolResult>,
        audit: List<AuditEntry>,
        record: TaskRecord,
        log: TaskReceipts.StaleInputs,
        elsewhere: List<TaskChecks.Ran> = emptyList(),
    ): List<ReceiptCheck> {
        val last = checks.groupBy { it.kind }.values.map { it.last() }.filter { it.confirmed }
        if (last.isEmpty()) return checks
        val end = record.endedAt ?: Long.MAX_VALUE
        val messages = path.filter { it.createdAt in record.startedAt..end }
        val own = messages.mapTo(HashSet()) { it.id }
        val turns = TranscriptEdits.turns(path).filterKeys { it in own }.values.toSet()
        val calls = calls(messages, results)
        val tracked = turns.flatMap { log.changes[it].orEmpty() }.filter { it.at <= end }.map { c -> if ((c.undoneAt ?: 0L) > end) c.copy(undoneAt = null) else c }
        val untracked = TranscriptEdits.of(path, log.scope.projectFolder).filter { it.messageId in own && it.turn !in log.trackedTurns }
        val ownAudit = audit.filter { it.conversationId == record.conversationId && it.startedAt in record.startedAt..end }
        val scope = log.scope.copy(ignored = log.scope.ignored + reports(messages))
        val changes = tracked + untracked
        return checks.map { c ->
            if (last.none { it === c }) return@map c
            val at = elsewhere.lastOrNull { it.messageId == c.messageId && it.callId == c.callId }?.startedAt ?: start(c, messages, results, ownAudit)
            val run = StaleChecks.Run(c.callId, c.kind, c.confirmed, at, c.messageId)
            // Its own chat's calls in order, then what the others did after it started.
            val (its, others) = elsewhere.partition { it.messageId == c.messageId }
            val later = others.filter { it.startedAt > at }.map { it.call() }
            val mine = if (c.inChat) calls + later else its.map { it.call() } + calls.filter { startedAt(it, messages, ownAudit) > at } + later
            val v = StaleChecks.judge(listOf(run), mine, changes, scope)[run.key] ?: return@map c
            c.copy(outdatedBy = v.changed.take(KEPT), outdatedCount = v.changed.size, mayBeOutdated = v.mayHaveChanged)
        }
    }

    private fun startedAt(call: StaleChecks.Call, messages: List<Message>, audit: List<AuditEntry>): Long =
        audit.firstOrNull { it.callId == call.id }?.startedAt ?: messages.firstOrNull { it.id == call.messageId }?.createdAt ?: 0

    /** The task's calls in order, through `call_tool` as what they ran (docs/design/tool-discovery.md). */
    private fun calls(messages: List<Message>, results: Map<String, Part.ToolResult>): List<StaleChecks.Call> =
        messages.filter { it.role == Role.ASSISTANT }.flatMap { m ->
            m.toolCalls.map { c ->
                val (name, args) = DiscoveryTools.unwrap(c.name, c.argumentsJson)
                val r = results[ToolPairs.key(m.id, c.id)]
                val ran = r != null && if (name in CommandCalls.TOOLS) CommandCalls.ran(r.content) else !r.isError
                StaleChecks.Call(c.id, name, CommandCalls.command(args), CommandCalls.argument(args, "cwd"), ran, m.id)
            }
        }

    /**
     * When the run started: its entry in this chat's [audit] log within the task; else the time of the result that
     * answers its reply less the duration the status line gives; else when the reply was stored.
     */
    private fun start(c: ReceiptCheck, messages: List<Message>, results: Map<String, Part.ToolResult>, audit: List<AuditEntry>): Long {
        audit.firstOrNull { it.callId == c.callId }?.let { return it.startedAt }
        val at = messages.indexOfFirst { it.id == c.messageId }
        val reply = messages.getOrNull(at)
        val result = results[ToolPairs.key(c.messageId, c.callId)]
        val call = reply?.toolCalls?.firstOrNull { it.id == c.callId }
        val duration = if (call != null && result != null) {
            Verification.ofRunCommand(DiscoveryTools.unwrap(call.name, call.argumentsJson).second, result.content, result.isError)?.durationMs
        } else {
            null
        }
        val resultAt = messages.drop(at + 1).firstOrNull { m -> m.role == Role.TOOL && m.parts.any { it is Part.ToolResult && it.callId == c.callId } }?.createdAt
        return if (at >= 0 && resultAt != null && duration != null) resultAt - duration else reply?.createdAt ?: 0
    }

    /** What the task's workflow names as its research report: never a reason for a run to be out of date. */
    fun reports(messages: List<Message>): Set<String> =
        messages.firstNotNullOfOrNull { WorkflowRender.planIn(it) }?.checks.orEmpty()
            .filter { it.kind == WorkflowCheck.CheckKind.RESEARCH_REPORT }
            .map { it.value.trim().trimStart('/').removePrefix("./") }.filter { it.isNotEmpty() }.toSet()
}
