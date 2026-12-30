package dev.locus.core.model

/**
 * How a kind of check stands when the run ends, the worst first: a result names the first of them. [MAYBE_OUTDATED] passed,
 * but a later command may have changed files where Locus doesn't see it: it reads as a pass and is never shown as a sure one.
 */
enum class CheckState { FAILED, TIMED_OUT, UNCLEAR, OUTDATED, MAYBE_OUTDATED, PASSED }

/** The tests, the build or the checks of a run, as they stood at its end; [tests]: how many passed, or failed, when the runner said. */
data class CheckEnd(val kind: Verification.Kind, val state: CheckState, val tests: Int? = null)

/**
 * How each kind of [checks] (a run's, in order) ended, the worst first: what the run's result, its details, Home, the
 * notification and the export all say (docs/design/task-receipt.md). The last run of a kind decides: a failure fixed and run
 * again is a pass. But only a run in the same place that checks at least the same again clears a failure
 * ([Verification.covers]); after a narrower or different one the kind is unclear, so a run never reads as passed with a
 * failure left behind.
 */
fun checkEnds(checks: List<ReceiptCheck>): List<CheckEnd> = checks.groupBy { it.kind }.map { (kind, runs) ->
    val last = runs.last()
    val state = when {
        last.passed == false -> CheckState.FAILED
        last.passed == null -> CheckState.TIMED_OUT
        last.uncertain || !clearsEarlier(runs) -> CheckState.UNCLEAR
        last.outdated -> CheckState.OUTDATED
        last.mayBeOutdated -> CheckState.MAYBE_OUTDATED
        else -> CheckState.PASSED
    }
    CheckEnd(kind, state, last.tests)
}.sortedWith(compareBy({ it.state }, { it.kind }))

/** The one state [ends] come to, and the kind it's about: null when several kinds stand the same. Null without checks. */
fun worstEnd(ends: List<CheckEnd>): Pair<Verification.Kind?, CheckState>? =
    ends.firstOrNull()?.let { worst -> ends.filter { it.state == worst.state }.map { it.kind }.distinct().singleOrNull() to worst.state }

/** Whether every run that didn't pass was checked again by a later one that did. */
private fun clearsEarlier(runs: List<ReceiptCheck>): Boolean = runs.withIndex().filter { it.value.passed != true }.all { (at, failed) ->
    runs.drop(at + 1).any { later ->
        val again = later.scope
        val before = failed.scope
        later.passed == true && !later.uncertain && later.place == failed.place && again != null && before != null && Verification.covers(again, before)
    }
}
