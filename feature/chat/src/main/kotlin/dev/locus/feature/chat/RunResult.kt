package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Tone
import dev.locus.core.markdown.code.CodeLanguage
import dev.locus.core.model.CheckEnd
import dev.locus.core.model.CheckState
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
 * TalkBack reads. [filled]: the state's colour fills it ([fillsResult]). [onOpen] shows the run's details; null where there are none.
 */
@Immutable
internal class ResultHead(val result: RunResult, val spoken: String, val filled: Boolean, val onOpen: (() -> Unit)?)

/**
 * Whether a result is filled with its state's colour: only while it's the chat's latest run ([current]) and nothing else asks
 * for the user ([settled], [RowState.settled]). Never for a run an error ended: the error itself is what's red.
 */
internal fun fillsResult(outcome: TaskOutcome?, current: Boolean, settled: Boolean): Boolean = settled && current && outcome != TaskOutcome.FAILED

private const val SEPARATOR = " · "

/** What a result is made of, whichever agent ran. [changed]: every file the run changed, undone ones too; [files] says how many stand. */
private class Facts(
    val outcome: TaskOutcome,
    val outcomeLabel: String,
    val durationMs: Long?,
    val checks: List<CheckEnd>,
    val changed: List<TrackedChange>,
    val files: String?,
    val rest: List<String>,
)

/** A Locus run's result. */
internal fun runResult(resources: Resources, item: ChatItem.Receipt): RunResult {
    val r = item.receipt
    val untested = r.checks.isEmpty() && item.files.none { it.undone } && item.files.any { it.isCode }
    val facts = Facts(
        outcome = r.outcome,
        outcomeLabel = receiptOutcomeLabel(resources, r),
        durationMs = r.durationMs,
        checks = r.checkEnds,
        changed = item.files,
        files = filesChanged(resources, r.files),
        rest = listOfNotNull(
            // Only where Locus saw everything that ran.
            resources.getString(R.string.chat_result_no_tests).takeIf { untested && !r.checksUnknown && !item.testedBefore && r.outcome == TaskOutcome.DONE },
            r.workflow?.takeIf { it.checks.isNotEmpty() }?.let { w -> resources.getQuantityString(R.plurals.chat_receipt_summary_workflow_checks, w.checks.size, w.passed, w.checks.size) },
            receiptCost(resources, r).takeIf { r.cost != null },
        ),
    )
    return result(resources, facts, receiptLineTone(r, untested))
}

/**
 * A coding agent's turn ([outcomeLabel], [cost] as the agent reported it). [checks]: the tests its own steps show
 * (`agentChecks`). It may have run others Locus didn't see, so without any nothing is claimed about tests, and it isn't green.
 */
internal fun turnResult(resources: Resources, outcome: TaskOutcome, outcomeLabel: String, durationMs: Long?, cost: String?, files: List<TrackedChange>, checks: List<CheckEnd> = emptyList()): RunResult {
    val facts = Facts(outcome, outcomeLabel, durationMs, checks, files, filesChanged(resources, files.count { !it.undone }), listOfNotNull(cost))
    return result(resources, facts, if (outcome == TaskOutcome.DONE) checksTone(checks, unsure = checks.isEmpty()) else receiptTone(outcome))
}

private fun result(resources: Resources, facts: Facts, tone: Tone): RunResult {
    val done = facts.outcome == TaskOutcome.DONE
    val time = facts.durationMs?.let { durationInWords(resources, it) }
    val undo = undoneText(resources, facts.changed)
    val checks = facts.checks.map { checkText(resources, it, afterUndo = undo != null) }
    // Finished: what came of it. Anything else: that it didn't finish. After an undo: that, with the rest under it.
    val files = listOfNotNull(facts.files.takeIf { undo == null })
    val says = listOfNotNull(undo) + if (done) checks.take(1) + files + checks.drop(1) else listOf(facts.outcomeLabel) + files + checks
    val title = says.firstOrNull() ?: facts.outcomeLabel
    val doneIn = if (done && says.isNotEmpty()) time?.let { resources.getString(R.string.chat_result_done_in, it) } else time
    return RunResult(
        title = title.replaceFirstChar { it.titlecase(resources.configuration.locales[0]) },
        detail = (listOfNotNull(doneIn) + says.drop(1) + facts.rest).joinToString(SEPARATOR),
        // Undone: the state the colour stood for is no longer there.
        tone = if (undo != null) Tone.Neutral else tone,
        icon = if (undo != null) LocusIcons.Restore else resultIcon(facts.outcome, tone),
    )
}

private fun resultIcon(outcome: TaskOutcome, tone: Tone): ImageVector = when {
    outcome == TaskOutcome.FAILED || outcome == TaskOutcome.DONE && tone == Tone.Critical -> LocusIcons.Close
    outcome == TaskOutcome.DONE -> if (tone == Tone.Caution) LocusIcons.Alert else LocusIcons.Check
    outcome == TaskOutcome.BUDGET -> LocusIcons.Gauge
    outcome == TaskOutcome.PARKED -> LocusIcons.Pause
    else -> LocusIcons.Stop
}

private fun filesChanged(resources: Resources, n: Int): String? = n.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_result_files, it, it) }

/**
 * "Undid the changes to 3 files", "1 of 3 files undone"; null while all of them stand. A file changed in two parts of the
 * run counts once, as undone when both are, or when that's all there is to say.
 */
private fun undoneText(resources: Resources, changed: List<TrackedChange>): String? {
    val files = changed.groupBy { it.path }.values
    val undone = files.count { parts -> parts.all { it.undone } }.takeIf { it > 0 } ?: files.count { parts -> parts.any { it.undone } }
    return when {
        undone == 0 -> null
        changed.all { it.undone } -> resources.getQuantityString(R.plurals.chat_changes_title_undone, undone, undone)
        else -> resources.getQuantityString(R.plurals.chat_result_undone_some, files.size, undone, files.size)
    }
}

/** "44 tests passed", "build failed". [afterUndo]: they ran on the files as they were. */
private fun checkText(resources: Resources, check: CheckEnd, afterUndo: Boolean): String {
    val counted = check.tests?.let { n ->
        when (check.state) {
            CheckState.PASSED, CheckState.MAYBE_OUTDATED -> resources.getQuantityString(R.plurals.chat_result_tests_passed, n, n)
            CheckState.FAILED -> resources.getQuantityString(R.plurals.chat_result_tests_failed, n, n)
            else -> null
        }
    }
    val text = counted ?: resources.getString(checkPhrase(check.kind, check.state))
    return if (afterUndo && check.state != CheckState.OUTDATED) resources.getString(R.string.chat_result_before_undo, text) else text
}

/** A file tests could say something about: one in a language Locus knows, not a note or a picture. */
private val TrackedChange.isCode: Boolean get() = !undone && !isDirectory && !binary && CodeLanguage.forFile(path) != null
