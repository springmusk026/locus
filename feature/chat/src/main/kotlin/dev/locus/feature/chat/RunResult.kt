package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Tone
import dev.locus.core.markdown.code.CodeLanguage
import dev.locus.core.model.TaskOutcome

/**
 * How a run ended, in the words both chat kinds show (docs/design/task-receipt.md): the [title] says the state ("44 tests
 * passed", "Stopped by you"), [detail] the rest ("Done in 5m 12s · 3 files changed"). [tone] is the state's.
 */
@Immutable
internal data class RunResult(val title: String, val detail: String, val tone: Tone, val icon: ImageVector) {
    /** As one line, for a run that made nothing. */
    val line: String get() = listOf(title, detail).filter { it.isNotEmpty() }.joinToString(SEPARATOR)
}

/**
 * A [RunResult] as it's drawn, in Locus's chats and the coding agents' (docs/design/task-receipt.md). [spoken] is what
 * TalkBack reads. [filled]: the state's colour fills it, only while it is the chat's latest run and nothing else asks for
 * the user ([RowState.settled]). [onOpen] shows the run's details; null where there are none.
 */
@Immutable
internal class ResultHead(val result: RunResult, val spoken: String, val filled: Boolean, val onOpen: (() -> Unit)?)

private const val SEPARATOR = " · "

/** What a result is made of, whichever agent ran: [says] are its parts, the one for the title first. */
private class Facts(val outcome: TaskOutcome, val outcomeLabel: String, val durationMs: Long?, val checks: List<String>, val files: String?, val rest: List<String>)

/** A Locus run's result. [files]: the turn's changed files, where they stand under it. */
internal fun runResult(resources: Resources, item: ChatItem.Receipt, files: List<TrackedChange> = emptyList()): RunResult {
    val r = item.receipt
    val undone = files.count { it.undone }
    val untested = r.outcome == TaskOutcome.DONE && r.checks.isEmpty() && undone == 0 && files.any { it.isCode }
    val facts = Facts(
        outcome = r.outcome,
        outcomeLabel = receiptOutcomeLabel(resources, r),
        durationMs = r.durationMs,
        checks = item.checks.map { checkText(resources, it, afterUndo = undone > 0) },
        files = filesChanged(resources, r.files),
        rest = listOfNotNull(
            resources.getString(R.string.chat_result_no_tests).takeIf { untested },
            r.workflow?.takeIf { it.checks.isNotEmpty() }?.let { w -> resources.getQuantityString(R.plurals.chat_receipt_summary_workflow_checks, w.checks.size, w.passed, w.checks.size) },
            receiptCost(resources, r).takeIf { r.cost != null },
        ),
    )
    return result(resources, facts, receiptLineTone(r, item.checks), files)
}

/** A coding agent's turn ([outcomeLabel], [cost] as the agent reported it): it doesn't say what it tested, so nothing is claimed about that. */
internal fun turnResult(resources: Resources, outcome: TaskOutcome, outcomeLabel: String, durationMs: Long?, cost: String?, files: List<TrackedChange>): RunResult =
    result(resources, Facts(outcome, outcomeLabel, durationMs, emptyList(), filesChanged(resources, files.count { !it.undone }), listOfNotNull(cost)), receiptTone(outcome), files)

private fun result(resources: Resources, facts: Facts, tone: Tone, files: List<TrackedChange>): RunResult {
    val done = facts.outcome == TaskOutcome.DONE
    val undone = files.count { it.undone }
    val time = facts.durationMs?.let { durationInWords(resources, it) }
    // Finished: what came of it. Anything else: that it didn't finish.
    val says = (if (done) facts.checks.take(1) + listOfNotNull(facts.files) + facts.checks.drop(1) else listOf(facts.outcomeLabel) + listOfNotNull(facts.files) + facts.checks)
        .ifEmpty { listOf(facts.outcomeLabel) }
    val undo = undoneText(resources, undone, files.size)
    val title = undo ?: says.first()
    val rest = if (undo == null) says.drop(1) else says.filter { it != facts.files }
    val doneIn = if (done && title != facts.outcomeLabel) time?.let { resources.getString(R.string.chat_result_done_in, it) } else time
    return RunResult(
        title = title.replaceFirstChar { it.titlecase(resources.configuration.locales[0]) },
        detail = (listOfNotNull(doneIn) + rest + facts.rest).joinToString(SEPARATOR),
        // Undone: the state the colour stood for is no longer there.
        tone = if (undo != null) Tone.Neutral else tone,
        icon = if (undo != null) LocusIcons.Restore else resultIcon(facts.outcome, tone),
    )
}

private fun resultIcon(outcome: TaskOutcome, tone: Tone): ImageVector = when {
    outcome == TaskOutcome.DONE -> if (tone == Tone.Caution) LocusIcons.Alert else LocusIcons.Check
    outcome == TaskOutcome.FAILED -> LocusIcons.Close
    outcome == TaskOutcome.BUDGET -> LocusIcons.Gauge
    outcome == TaskOutcome.PARKED -> LocusIcons.Pause
    else -> LocusIcons.Stop
}

private fun filesChanged(resources: Resources, n: Int): String? = n.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_result_files, it, it) }

/** "Undid the changes to 3 files", "1 of 3 files undone"; null while all of them stand. */
private fun undoneText(resources: Resources, undone: Int, all: Int): String? = when (undone) {
    0 -> null
    all -> resources.getQuantityString(R.plurals.chat_changes_title_undone, all, all)
    else -> resources.getQuantityString(R.plurals.chat_result_undone_some, all, undone, all)
}

/** "44 tests passed", "build failed". [afterUndo]: what passed did so with the files as they were. */
private fun checkText(resources: Resources, check: CheckEnd, afterUndo: Boolean): String {
    val counted = check.tests?.let { n ->
        when (check.state) {
            CheckState.PASSED -> resources.getQuantityString(R.plurals.chat_result_tests_passed, n, n)
            CheckState.FAILED -> resources.getQuantityString(R.plurals.chat_result_tests_failed, n, n)
            else -> null
        }
    }
    val text = counted ?: resources.getString(checkPhrase(check.kind, check.state))
    return if (afterUndo && check.state == CheckState.PASSED) resources.getString(R.string.chat_result_before_undo, text) else text
}

/** A file tests could say something about: one in a language Locus knows, not a note or a picture. */
private val TrackedChange.isCode: Boolean get() = !undone && !isDirectory && !binary && CodeLanguage.forFile(path) != null
