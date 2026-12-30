package dev.locus.feature.chat

import android.content.res.Resources
import dev.locus.core.model.Verification

/** A transcript row: one item, or a run of a turn's work (tool calls and the narration between them). */
sealed interface TranscriptRow {
    val key: String

    /**
     * What kind of composable the row becomes, for `LazyColumn`'s `contentType`: Compose reuses a
     * scrolled-away row's composition only for a row of the same type.
     */
    val contentType: Any

    data class Single(val item: ChatItem) : TranscriptRow {
        override val key get() = item.key
        override val contentType: Any get() = item::class
    }

    /** Keyed by its first step, so the group keeps its identity (and expanded state) as steps are added. */
    data class Steps(val steps: List<ChatItem>) : TranscriptRow {
        override val key get() = "steps:" + steps.first().key
        override val contentType: Any get() = Steps::class
    }

    /** The files a turn sent, as one list ([ChatFilesGroup]); keyed by its first, as [Steps] is. */
    data class Files(val files: List<ChatItem.SentFile>) : TranscriptRow {
        override val key get() = "files:" + files.first().key
        override val contentType: Any get() = Files::class
    }

    /** Whether this row shows the message with [key] (its own item, one of its steps, or one of its files). */
    fun containsKey(key: String): Boolean = when (this) {
        is Single -> item.key == key
        is Steps -> steps.any { it.key == key }
        is Files -> files.any { it.key == key }
    }
}

/** A turn's intermediate work: tool calls, narration, reasoning between steps, and build and test runs. */
private fun ChatItem.isStep() =
    this is ChatItem.ToolCall || this is ChatItem.Note || (this is ChatItem.Thought && inSteps) || this is ChatItem.Verification

/**
 * [items] as rows: a turn's consecutive work shares one section (verification runs included, so a
 * build-fix-rerun loop stays one card), the files it sent one list, and a receipt its reply carries
 * shows no row of its own.
 */
internal fun groupSteps(items: List<ChatItem>): List<TranscriptRow> {
    val rows = mutableListOf<TranscriptRow>()
    val run = mutableListOf<ChatItem>()
    val files = mutableListOf<ChatItem.SentFile>()
    fun flush() {
        if (run.isNotEmpty()) rows += TranscriptRow.Steps(run.toList())
        if (files.isNotEmpty()) rows += TranscriptRow.Files(files.toList())
        run.clear()
        files.clear()
    }
    items.forEach {
        when {
            it.isStep() -> {
                if (files.isNotEmpty()) flush()
                run += it
            }
            it is ChatItem.SentFile -> {
                if (run.isNotEmpty()) flush()
                files += it
            }
            it is ChatItem.Receipt && it.attached -> Unit
            else -> { flush(); rows += TranscriptRow.Single(it) }
        }
    }
    flush()
    return rows
}

/** A file Locus's own agent sent (send_file), for the chat's file list. */
internal fun ChatItem.SentFile.asChatFile(): ChatFile = ChatFile(
    key = key,
    name = file?.name ?: path.substringAfterLast('/'),
    path = file?.relativePath ?: path,
    status = if (file != null) ChatFile.Status.READY else ChatFile.Status.GONE,
    info = file,
    note = note,
)

/** One build, test or check run in a turn's work: its call, and how it went (null while it runs, or when it never finished). */
internal data class CheckRun(val call: ChatItem.ToolCall, val outcome: dev.locus.core.model.Verification.Outcome?)

/**
 * Every run of one kind of check (tests, a build, a lint or type check) in a turn's work, shown as one
 * row: the latest result, a dot per run, the earlier runs a tap away. Grouped by kind rather than by
 * exact command, so `npm test`, `npm test -- -u` and `npx vitest run` in a fix-and-rerun loop are one
 * row; a chained command counts as the check it ends with (`npm run test:browser && npm run lint` is a check).
 */
internal data class CheckGroup(val kind: dev.locus.core.model.Verification.Kind, val runs: List<CheckRun>) {
    val key: String get() = "checks:" + runs.first().call.key
    val latest: CheckRun get() = runs.last()
}

/** The command a run_command call runs, from its arguments; null for anything else. */
internal fun commandOf(call: ChatItem.ToolCall): String? =
    if (call.name != "run_command") null
    else runCatching {
        (kotlinx.serialization.json.Json.parseToJsonElement(call.argumentsJson) as kotlinx.serialization.json.JsonObject)["command"]
            ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
    }.getOrNull()

/**
 * A step that belongs to a [CheckGroup]: a finished verification, or a build or test run_command
 * still going (or cut off), so a rerun updates the group's row in place instead of adding a step.
 */
internal fun checkRunOf(step: ChatItem): CheckRun? = when (step) {
    is ChatItem.Verification -> CheckRun(step.call, step.outcome)
    is ChatItem.ToolCall -> if (step.result == null && commandOf(step)?.let(dev.locus.core.model.Verification::detect) != null) CheckRun(step, null) else null
    else -> null
}

/** [steps]' check runs grouped by kind, in the order each kind first ran. */
internal fun checkGroups(steps: List<ChatItem>): List<CheckGroup> {
    val byKind = linkedMapOf<dev.locus.core.model.Verification.Kind, MutableList<CheckRun>>()
    steps.forEach { step ->
        val run = checkRunOf(step) ?: return@forEach
        val kind = run.outcome?.command?.kind ?: commandOf(run.call)?.let(dev.locus.core.model.Verification::detect)?.kind ?: return@forEach
        byKind.getOrPut(kind) { mutableListOf() } += run
    }
    return byKind.map { (kind, runs) -> CheckGroup(kind, runs) }
}

/** How a run went, for its dot and icon: [running] is whether the run with no result is still going. */
internal enum class RunState { PASSED, FAILED, UNCLEAR, TIMED_OUT, RUNNING, STOPPED }

internal fun runState(run: CheckRun, running: Boolean): RunState = when (run.outcome?.verdict) {
    null -> if (running) RunState.RUNNING else RunState.STOPPED
    dev.locus.core.model.Verification.Verdict.PASSED -> RunState.PASSED
    dev.locus.core.model.Verification.Verdict.FAILED -> RunState.FAILED
    dev.locus.core.model.Verification.Verdict.UNCERTAIN -> RunState.UNCLEAR
    dev.locus.core.model.Verification.Verdict.TIMED_OUT -> RunState.TIMED_OUT
}

/**
 * The group's row in words: "Tests passed" for a single run; "Tests · passed on run 5 of 5",
 * "Build · failed on run 2 of 2", "Tests · finished on run 3 of 3" (exit status unclear),
 * "Tests · running (run 4)" when there were several.
 */
internal fun checkGroupLabel(resources: Resources, group: CheckGroup, running: Boolean): String {
    val runs = group.runs.size
    val res = checkLabelRes(group.kind, runState(group.latest, running), many = runs > 1)
    return if (runs > 1) resources.getString(res, runs) else resources.getString(res)
}

/** One string per kind and state, since the kind's noun decides the gender of the state in other languages. */
private fun checkLabelRes(kind: Verification.Kind, state: RunState, many: Boolean): Int = when (kind) {
    Verification.Kind.TEST -> when (state) {
        RunState.RUNNING -> if (many) R.string.chat_checks_tests_running_n else R.string.chat_checks_tests_running
        RunState.PASSED -> if (many) R.string.chat_checks_tests_passed_n else R.string.chat_checks_tests_passed
        RunState.FAILED -> if (many) R.string.chat_checks_tests_failed_n else R.string.chat_checks_tests_failed
        RunState.UNCLEAR -> if (many) R.string.chat_checks_tests_finished_n else R.string.chat_checks_tests_finished
        RunState.TIMED_OUT -> if (many) R.string.chat_checks_tests_timedout_n else R.string.chat_checks_tests_timedout
        RunState.STOPPED -> if (many) R.string.chat_checks_tests_stopped_n else R.string.chat_checks_tests_stopped
    }
    Verification.Kind.BUILD -> when (state) {
        RunState.RUNNING -> if (many) R.string.chat_checks_build_running_n else R.string.chat_checks_build_running
        RunState.PASSED -> if (many) R.string.chat_checks_build_passed_n else R.string.chat_checks_build_passed
        RunState.FAILED -> if (many) R.string.chat_checks_build_failed_n else R.string.chat_checks_build_failed
        RunState.UNCLEAR -> if (many) R.string.chat_checks_build_finished_n else R.string.chat_checks_build_finished
        RunState.TIMED_OUT -> if (many) R.string.chat_checks_build_timedout_n else R.string.chat_checks_build_timedout
        RunState.STOPPED -> if (many) R.string.chat_checks_build_stopped_n else R.string.chat_checks_build_stopped
    }
    Verification.Kind.CHECK -> when (state) {
        RunState.RUNNING -> if (many) R.string.chat_checks_check_running_n else R.string.chat_checks_check_running
        RunState.PASSED -> if (many) R.string.chat_checks_check_passed_n else R.string.chat_checks_check_passed
        RunState.FAILED -> if (many) R.string.chat_checks_check_failed_n else R.string.chat_checks_check_failed
        RunState.UNCLEAR -> if (many) R.string.chat_checks_check_finished_n else R.string.chat_checks_check_finished
        RunState.TIMED_OUT -> if (many) R.string.chat_checks_check_timedout_n else R.string.chat_checks_check_timedout
        RunState.STOPPED -> if (many) R.string.chat_checks_check_stopped_n else R.string.chat_checks_check_stopped
    }
}

/**
 * Keeps instances across transcript emissions (docs/design/transcript-reads.md). The transcript is
 * derived again whenever the chat changes, which makes new objects for rows that didn't change. Rows
 * are compared by identity when their type isn't stable to Compose (lists, classes from non-Compose
 * modules), so new objects would recompose every visible row. [keep] hands back the previous instance
 * for each element equal to the one it had under the same key, and the previous list itself when
 * nothing changed, so unchanged rows skip recomposition.
 *
 * Not thread-safe: use it from one coroutine (the transcript flow).
 */
internal class InstanceKeeper<T : Any>(private val key: (T) -> String) {
    private var last: List<T> = emptyList()
    private var byKey: Map<String, T> = emptyMap()

    fun keep(next: List<T>): List<T> {
        var same = next.size == last.size
        val kept = next.mapIndexed { i, item ->
            val old = byKey[key(item)]
            val chosen = if (old != null && (old === item || old == item)) old else item
            if (same && last[i] !== chosen) same = false
            chosen
        }
        if (same) return last
        last = kept
        byKey = kept.associateBy(key)
        return kept
    }
}

/** While a run is going, no plan is waiting on the user. The same list when nothing changes. */
internal fun List<ChatItem>.markWaitingPlan(waiting: Boolean): List<ChatItem> =
    if (waiting || none { it is ChatItem.Plan && it.status == PlanStatus.Waiting }) this
    else map { if (it is ChatItem.Plan && it.status == PlanStatus.Waiting) it.copy(status = PlanStatus.Answered) else it }

/** [markWaitingPlan] for rows (plans are always rows of their own). */
internal fun List<TranscriptRow>.markWaitingPlanRows(waiting: Boolean): List<TranscriptRow> =
    if (waiting || none { it is TranscriptRow.Single && it.item is ChatItem.Plan && it.item.status == PlanStatus.Waiting }) this
    else map { row ->
        val item = (row as? TranscriptRow.Single)?.item
        if (item is ChatItem.Plan && item.status == PlanStatus.Waiting) TranscriptRow.Single(item.copy(status = PlanStatus.Answered)) else row
    }
