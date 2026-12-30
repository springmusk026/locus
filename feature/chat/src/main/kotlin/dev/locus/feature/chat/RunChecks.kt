package dev.locus.feature.chat

import androidx.compose.runtime.Immutable
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.Verification

/** How a kind of check stands when the run ends, the worst first: a result names the first of them. */
enum class CheckState { FAILED, TIMED_OUT, UNCLEAR, OUTDATED, PASSED }

/** The tests, the build or the checks of a run, as they stood at its end; [tests]: how many passed, or failed, when the runner said. */
@Immutable
data class CheckEnd(val kind: Verification.Kind, val state: CheckState, val tests: Int? = null)

/**
 * How each kind of [r]'s checks ended, the worst first. The last run of a kind decides: a failure fixed and run again is
 * a pass. But only a run that checks at least the same again clears a failure ([Verification.covers]); after a narrower or
 * different one the kind is unclear, so a run never reads as passed with a failure left behind. [runs] are the chat's
 * check cards by key, which hold the commands and the counts.
 */
internal fun checkEnds(r: TaskReceipt, runs: Map<String, ChatItem.Verification> = emptyMap()): List<CheckEnd> {
    fun card(c: ReceiptCheck) = runs["${c.messageId}:${c.callId}"]
    return r.checks.groupBy { it.kind }.map { (kind, all) ->
        val last = all.last()
        val state = when {
            last.passed == false -> CheckState.FAILED
            last.passed == null -> CheckState.TIMED_OUT
            last.uncertain || !clearsEarlier(all.map { it to card(it) }) -> CheckState.UNCLEAR
            last.outdated -> CheckState.OUTDATED
            else -> CheckState.PASSED
        }
        CheckEnd(kind, state, card(last)?.outcome?.takeIf { kind == Verification.Kind.TEST }?.let { testCount(it, state) })
    }.sortedWith(compareBy({ it.state }, { it.kind }))
}

/** Whether every run that didn't pass was checked again by a later one that did. */
private fun clearsEarlier(runs: List<Pair<ReceiptCheck, ChatItem.Verification?>>): Boolean {
    val scopes = runs.map { (_, card) -> card?.let { Verification.scope(runCommand(it.call)) } }
    return runs.indices.filter { runs[it].first.passed != true }.all { failed ->
        val earlier = scopes[failed]
        (failed + 1..runs.lastIndex).any { i ->
            val later = scopes[i]
            runs[i].first.passed == true && !runs[i].first.uncertain && later != null && earlier != null && Verification.covers(later, earlier)
        }
    }
}

/** How many tests passed (or failed, when they did), from the runner's own tally; null when it gave none. */
internal fun testCount(o: Verification.Outcome, state: CheckState): Int? = when (state) {
    CheckState.FAILED -> o.failureCount.takeIf { it > 0 } ?: o.summary?.let(FAILED_TESTS::find)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
    CheckState.PASSED -> o.summary?.let { s ->
        PASSED_TESTS.firstNotNullOfOrNull { it.find(s) }?.groupValues?.get(1)?.toIntOrNull()
            // Maven counts what ran: only a tally with nothing skipped is what passed.
            ?: ALL_RAN.find(s)?.groupValues?.get(1)?.toIntOrNull()
    }?.takeIf { it > 0 }
    else -> null
}

/** "44 passed" (Jest, Vitest, pytest, Cargo), "Passed: 44" (.NET), "Ran 44 tests" (unittest). */
private val PASSED_TESTS = listOf(Regex("""\b(\d+) passed\b"""), Regex("""\bPassed:\s*(\d+)\b"""), Regex("""^Ran (\d+) tests?\b"""))
private val FAILED_TESTS = Regex("""\b(\d+) failed\b""")
private val ALL_RAN = Regex("""^Tests run: (\d+), .*Skipped: 0$""")

/** Where the receipts of the runs that ended in one turn show. */
internal class TurnReceipts(
    /** The run that heads the turn's changed files. */
    val onCard: ChatItem.Receipt?,
    /** The run the reply finished, for its details and, for a plain answer, its one fact. */
    val onReply: TaskReceipt?,
    /** The reply's run has its result under it. */
    val resultBelow: Boolean,
    /** The receipts before the turn's last, and the last. */
    val earlier: List<ChatItem.Receipt>,
    val last: List<ChatItem.Receipt>,
)

/**
 * The turn's last run is its result: at the top of the changed files when there are some, a row of its own when it only
 * ran checks. A run that finished with a reply and did neither stays one quiet fact beside the reply.
 */
internal fun turnReceipts(ended: List<TaskReceipt>, hasReply: Boolean, hasFiles: Boolean, checked: Map<String, ChatItem.Verification>): TurnReceipts {
    val last = ended.lastOrNull()
    val onReply = ended.lastOrNull { it.outcome == TaskOutcome.DONE }?.takeIf { hasReply }
    val result = last != null && (hasFiles || last.didWork)
    val items = ended.map { r ->
        val elsewhere = if (r === last && result) hasFiles else r === onReply
        ChatItem.Receipt("receipt:${r.taskId}", r, attached = elsewhere, checks = checkEnds(r, checked), asResult = r === last && result)
    }
    return TurnReceipts(
        onCard = items.lastOrNull()?.takeIf { hasFiles },
        onReply = onReply,
        resultBelow = result && onReply === last,
        earlier = items.dropLast(1),
        last = items.takeLast(1),
    )
}

/** The run changed files or ran checks: it has a result to show, not only an answer. */
internal val TaskReceipt.didWork: Boolean get() = files > 0 || checks.isNotEmpty() || workflow?.checks?.isNotEmpty() == true

/** Only the latest run's result is [ChatItem.Receipt.current]: a message after it makes it history. */
internal fun List<ChatItem>.markEarlierResults(): List<ChatItem> {
    val lastAsk = indexOfLast { it is ChatItem.User && !it.midTask }
    return mapIndexed { i, item ->
        when {
            i > lastAsk -> item
            item is ChatItem.Receipt -> item.copy(current = false)
            item is ChatItem.Changes && item.result != null -> item.copy(result = item.result.copy(current = false))
            else -> item
        }
    }
}
