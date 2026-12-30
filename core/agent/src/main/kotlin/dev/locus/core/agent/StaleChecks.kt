package dev.locus.core.agent

import dev.locus.core.model.GitTools
import dev.locus.core.model.Verification

/**
 * When a passing test, build or check run no longer vouches for the code (docs/design/task-receipt.md, "When a
 * result is out of date"): for each kind, the task's last run, if it passed, is out of date once a change that
 * matters came after it. A failed, timed out or unclear run keeps its status. One rule for the task receipt, the
 * workflow checks and the completion check (which reads its runs a little differently, see [CompletionEdits]).
 * Pure: calls, runs and changes in, paths out.
 *
 * "After" is the transcript's order for a change one of the chat's own calls made (a test and an edit can share a
 * reply and a millisecond), and the clock for anyone else's (a helper, a command found between two edits, an
 * undo): later than the run's start, so a helper's edit while the tests ran counts.
 */
object StaleChecks {
    /**
     * A tool call of the chat, in transcript order: its [command] and [cwd] when it ran one, whether it [ran], and the
     * reply it's in ([messageId]): call ids repeat in chats saved before they were unique, so a call is both.
     */
    data class Call(val id: String, val name: String, val command: String? = null, val cwd: String? = null, val ran: Boolean = true, val messageId: String = "") {
        val key: String get() = StaleChecks.key(messageId, id)
    }

    /** A test, build or check run: its call (in reply [messageId]), whether it [passed] (and can be trusted), and when it started. */
    data class Run(val callId: String, val kind: Verification.Kind, val passed: Boolean, val startedAt: Long, val messageId: String = "") {
        val key: String get() = StaleChecks.key(messageId, callId)
    }

    /** What the chat is: its project's folder (workspace-relative; null outside projects) and what's tracked there. */
    data class Scope(
        val projectFolder: String? = null,
        /** Commands' changes are tracked here: "Snapshot before shell commands", or the linked machine's sync. */
        val commandsTracked: Boolean = false,
        /** Commands whose changes weren't tracked all the same: their snapshot was skipped (core/data `ShellNote`). */
        val untrackedCalls: Set<String> = emptySet(),
        /** Paths that never count: what a workflow's `research_report` check names. */
        val ignored: Set<String> = emptySet(),
        /** False when the chat's project couldn't be read: nothing is then judged, rather than the whole workspace. */
        val known: Boolean = true,
    )

    /**
     * A last passing run's state: the paths (as the chat shows them) that changed after it, and, when none did,
     * whether a later command whose changes aren't tracked here may have changed files.
     */
    data class Verdict(val changed: List<String> = emptyList(), val mayHaveChanged: Boolean = false)

    /** Tools whose change the agent meant, even under an output folder. */
    private val FILE_TOOLS = CompletionCheck.EDIT_TOOLS + GitTools.RESTORE_FILE

    /** Tools that run a command or fetch files, whose changes Locus may not see. */
    private val MAY_CHANGE = setOf(RUN_COMMAND, "ssh_exec", "ssh_job_start", "linux_service_start", "sftp_download")

    /** A call's key: its reply's id and its own ([Call.key], [Run.key]). */
    fun key(messageId: String, callId: String): String = "$messageId/$callId"

    /** The verdict for each kind's last run in [runs] that passed, by [Run.key]; none when the [scope] isn't [Scope.known]. */
    fun judge(runs: List<Run>, calls: List<Call>, changes: List<CodeChange>, scope: Scope = Scope()): Map<String, Verdict> =
        if (!scope.known) {
            emptyMap()
        } else {
            runs.groupBy { it.kind }.values.map { it.last() }.filter { it.passed }.associate { run ->
                val changed = changedAfter(run, calls, changes, scope)
                run.key to Verdict(changed, mayHaveChanged = changed.isEmpty() && untrackedAfter(run, calls, scope))
            }
        }

    /** The paths that matter and changed after [run], in the order they first did, as the chat shows them. */
    fun changedAfter(run: Run, calls: List<Call>, changes: List<CodeChange>, scope: Scope = Scope()): List<String> {
        val t = Timeline(run, calls, scope)
        val (undone, standing) = changes.partition { it.undoneAt != null }
        val later = standing.filter(t::after) + undoneAfter(undone, t)
        return later.filter(t::counts).map { it.path }.distinct()
            .filterNot { path -> putBack(later.filter { it.path == path }, standing.filter { it.path == path && !t.after(it) }) }
            .map { shown(it, scope) }
    }

    /**
     * Whether a call after [run] (or [run]'s own command, past its check) may have changed files Locus doesn't track
     * here: a command that does more than read, check or commit, over SSH, or in a chat without command tracking.
     */
    fun untrackedAfter(run: Run, calls: List<Call>, scope: Scope = Scope()): Boolean {
        val at = calls.indexOfFirst { it.key == run.key }
        if (at < 0) return false
        val own = calls[at].takeIf { CommandSteps.editsAfterCheck(it.command) }
        return (listOfNotNull(own) + calls.drop(at + 1)).any { c ->
            c.ran && c.name in MAY_CHANGE && CommandSteps.changesFiles(c.command) &&
                !(c.name == RUN_COMMAND && scope.commandsTracked && c.id !in scope.untrackedCalls)
        }
    }

    /** [path] as the chat names it: relative to the project's folder in a project chat. */
    fun shown(path: String, scope: Scope): String = scope.projectFolder?.let { path.removePrefix("$it/") } ?: path

    /**
     * An undo after [Timeline.run] of a tracked change that was there when it ran: the tested code is gone. A change
     * made only after the run and then undone leaves the file as it was tested, so it isn't one.
     */
    private fun undoneAfter(undone: List<CodeChange>, t: Timeline): List<CodeChange> =
        undone.groupBy { it.row to it.path }.values.mapNotNull { edits ->
            val at = edits.first().undoneAt
            if (at != null && at > t.run.startedAt && edits.any { !t.after(it) }) {
                edits.last().copy(at = at, callId = "", created = false, deleted = false, afterSha256 = null, undoneAt = null)
            } else {
                null
            }
        }

    /** The file ends as the last change before the run left it (an edit put back), or absent as it was then. */
    private fun putBack(after: List<CodeChange>, before: List<CodeChange>): Boolean {
        val last = after.maxByOrNull { it.at }
        val earlier = before.maxByOrNull { it.at }
        val was = if (earlier != null) state(earlier) else ABSENT.takeIf { after.minByOrNull { it.at }?.created == true }
        return last != null && was != null && state(last) == was
    }

    private fun state(c: CodeChange): String? = c.afterSha256 ?: ABSENT.takeIf { c.deleted }

    private const val ABSENT = "absent"
    private const val RUN_COMMAND = "run_command"

    /** Whether [command] may change files ([CommandSteps.changesFiles]), for a coding agent's own commands. */
    fun mayChange(command: String?): Boolean = CommandSteps.changesFiles(command)

    /** One run's view of the chat: where each call stands relative to it, and which folder it covers. */
    private class Timeline(val run: Run, private val calls: List<Call>, val scope: Scope) {
        private val position = calls.withIndex().filter { it.value.id.isNotEmpty() }.associate { it.value.key to it.index }

        /** Call ids the chat has once: only those name a call alone (a tracked change knows no reply). */
        private val unique = calls.withIndex().filter { it.value.id.isNotEmpty() }.groupBy { it.value.id }
            .filterValues { it.size == 1 }.mapValues { it.value.single().index }
        private val runAt = position[run.key]
        private val runCall = runAt?.let { calls[it] }
        private val folder = CommandSteps.folder(runCall?.cwd, runCall?.command)

        /** Where [c]'s call is: by its reply and id, else by its id when that's the chat's only call with it. */
        private fun indexOf(c: CodeChange): Int? = if (c.messageId.isNotEmpty()) position[key(c.messageId, c.callId)] else unique[c.callId]

        /** The chat's own calls by their order; the run's own changes only past its check; anyone else's by time. */
        fun after(c: CodeChange): Boolean {
            val at = indexOf(c)
            return when {
                at == null || runAt == null -> c.at > run.startedAt
                at == runAt -> CommandSteps.editsAfterCheck(runCall?.command)
                else -> at > runAt
            }
        }

        /** Not what a build left (by a command that only checks, or a command's write to an output folder), and it matters. */
        fun counts(c: CodeChange): Boolean {
            val call = indexOf(c)?.let { calls[it] }
            val byChecks = call != null && call.name == RUN_COMMAND && CommandSteps.allChecks(call.command)
            return !byChecks && ChangePaths.matters(c.path, scope.projectFolder, folder, scope.ignored, byCommand = c.toolName !in FILE_TOOLS)
        }
    }
}
