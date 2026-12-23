package dev.locus.core.agent

import dev.locus.core.model.ConnectedFolders
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPairs
import dev.locus.core.model.Verification
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The completion check's "files changed after the last test or build, not checked since" ([CompletionCheck]), by
 * the same rule as the receipt ([StaleChecks]), per kind: tests, then an edit, then a passing build still leaves the
 * tests to run. The changes are the task's file tool calls in the transcript and, when the run can see them, its
 * tracked changes ([AgentConfig.trackedChanges]): a helper's edits, a command's under snapshots, a linked machine's.
 */
internal object CompletionEdits {
    /** The paths that changed (as the chat names them) and the kinds of run they came after, in kind order. */
    data class Result(val paths: List<String> = emptyList(), val kinds: List<Verification.Kind> = emptyList())

    private data class Entry(val index: Int, val message: Message, val call: StaleChecks.Call, val args: String, val result: Part.ToolResult)

    /**
     * The task's tracked changes from [hook], given the ids of the task's turns; null without one, or when it fails
     * (the check then reads the transcript alone, and the run never fails for it).
     */
    suspend fun tracked(hook: (suspend (Set<String>) -> List<CodeChange>?)?, transcript: List<Message>): List<CodeChange>? {
        val ask = hook ?: return null
        val turns = CompletionCheck.task(transcript).mapTo(HashSet()) { it.id }
        return runCatching { ask(turns) }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    /**
     * What changed after each kind's last run: tests and builds anywhere in the chat (a run in an earlier task still
     * counts for this task's edits, whatever it gave), lint and type checks of this task. A run of this task that
     * failed is the failed check's item instead. Only this task's changes count, from [taskFrom] on.
     */
    fun after(transcript: List<Message>, taskFrom: Int, tracked: List<CodeChange>?, projectFolder: String?): Result {
        val entries = entries(transcript)
        val calls = entries.map { it.call }
        val runs = Verification.Kind.entries.mapNotNull { kind ->
            entries.lastOrNull { e -> kindOf(e) == kind && (kind != Verification.Kind.CHECK || e.index >= taskFrom) }
                ?.takeIf { e -> e.index < taskFrom || exitCode(e.result) == 0 }
                ?.let { e -> StaleChecks.Run(e.call.id, kind, passed = true, startedAt(e, transcript)) }
        }
        val own = tracked.orEmpty().mapTo(HashSet()) { it.callId }
        val edits = entries.filter { it.index >= taskFrom && it.call.name in CompletionCheck.EDIT_TOOLS && !it.result.isError && it.call.id !in own }
            .map { e -> CodeChange(inProject(pathOf(e), projectFolder), e.message.createdAt, e.call.id, e.call.name) }
        val scope = StaleChecks.Scope(projectFolder, ignored = ReceiptStaleness.reports(listOfNotNull(transcript.getOrNull(taskFrom - 1))))
        val stale = runs.map { it.kind to StaleChecks.changedAfter(it, calls, edits + tracked.orEmpty(), scope) }.filter { it.second.isNotEmpty() }
        return Result(stale.flatMap { it.second }.distinct(), stale.map { it.first })
    }

    /** Every call that has a result, in order, with the index of the message it's in. */
    private fun entries(transcript: List<Message>): List<Entry> {
        val results = ToolPairs.results(transcript)
        return transcript.withIndex().filter { it.value.role == Role.ASSISTANT }.flatMap { (i, m) ->
            m.toolCalls.mapNotNull { c ->
                val r = results[ToolPairs.key(m.id, c.id)] ?: return@mapNotNull null
                val (name, args) = DiscoveryTools.unwrap(c.name, c.argumentsJson)
                val ran = if (name == "run_command") r.content.startsWith("Exit code") || r.content.startsWith("Stopped after") else !r.isError
                Entry(i, m, StaleChecks.Call(c.id, name, arg(args, "command"), arg(args, "cwd"), ran), args, r)
            }
        }
    }

    /** The kind of check a `run_command` that ran was; null for anything else. */
    private fun kindOf(e: Entry) = if (e.call.ran && e.call.name == "run_command") e.call.command?.let(Verification::detect)?.kind else null

    /** The run's result time less the duration on its status line; else when the reply that asked for it was stored. */
    private fun startedAt(e: Entry, transcript: List<Message>): Long {
        val duration = Verification.ofRunCommand(e.args, e.result.content, e.result.isError)?.durationMs
        val resultAt = transcript.drop(e.index + 1).firstOrNull { m -> m.parts.any { it is Part.ToolResult && it.callId == e.call.id } }?.createdAt
        return if (duration != null && resultAt != null) resultAt - duration else e.message.createdAt
    }

    private fun pathOf(e: Entry): String =
        (arg(e.args, "path") ?: arg(e.args, "to"))?.trim()?.removePrefix("./")?.trimStart('/')?.ifEmpty { null } ?: "a file (${e.call.name})"

    /** A file tool's path is the project folder's in a project chat (a connected folder's stays as it is). */
    private fun inProject(path: String, folder: String?): String =
        if (folder == null || path.startsWith(ConnectedFolders.PREFIX + "/")) path else "$folder/$path"

    private val EXIT = Regex("^Exit code (-?\\d+)")

    private fun exitCode(r: Part.ToolResult) = EXIT.find(r.content.lineSequence().firstOrNull().orEmpty())?.groupValues?.get(1)?.toIntOrNull()

    private fun arg(json: String, key: String): String? = runCatching {
        ((Json.parseToJsonElement(json) as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()
}
