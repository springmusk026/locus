package dev.locus.core.testing

/**
 * Runs [attempt] with a [Steps] that stops at write 1, then at write 2, and so on, once for each way to stop, until the
 * work ends without reaching the stop. That last, undisturbed pass is checked like the others.
 *
 * [attempt] builds the work on fresh files, arms the steps, runs it, starts the app again on what is left, and checks
 * it, all on virtual time. Every stop is tried even when an earlier one failed, and each failure names the way, the
 * number and the write. The check itself fails when there was nothing to stop, or when one of [expected] (names of
 * steps) wasn't among them: a wrapper that lost its writes must not pass.
 *
 * To run one stop again while debugging, pass [only], as the failure prints it.
 */
fun everyStep(
    expected: Set<String>,
    ways: List<Stop> = Stop.entries,
    only: Pair<Stop, Int>? = null,
    attempt: (Steps) -> Unit,
): List<String> {
    val failures = mutableListOf<Pair<String, Throwable>>()
    var all = emptyList<String>()
    for (way in if (only == null) ways else listOf(only.first)) {
        var n = only?.second ?: 1
        do {
            check(n <= MOST_STEPS) { "Still not done after $MOST_STEPS steps: does the work repeat itself? They were $all" }
            val steps = Steps(n, way)
            runCatching { attempt(steps) }.onFailure { failures += describe(steps, way, n) to it }
            if (steps.taken.size > all.size) all = steps.taken
            n++
        } while (only == null && steps.stopped != null)
    }
    if (failures.isNotEmpty()) throw report(failures)
    val missing = expected - all.toSet()
    val hollow = when {
        only != null -> "Only ${only.first} at step ${only.second} ran, and passed. Take `only` out again."
        all.isEmpty() -> "Nothing to stop at: the work made no write that is counted."
        missing.isNotEmpty() -> "Never stopped at $missing. The steps were $all"
        else -> null
    }
    if (hollow != null) throw AssertionError(hollow)
    return all
}

private fun describe(steps: Steps, way: Stop, n: Int): String {
    val at = steps.stopped?.let { "$way at step $n, $it (after ${steps.taken.dropLast(1).ifEmpty { listOf("nothing") }.joinToString()})" }
        ?: "Not stopped (the work ended after ${steps.taken.size} steps)"
    return "$at. Again: everyStep(only = Stop.$way to $n)"
}

private fun report(failures: List<Pair<String, Throwable>>): AssertionError {
    val lines = failures.joinToString("\n") { (where, e) -> "- $where\n    ${e.message?.lineSequence()?.joinToString("\n    ") ?: e}" }
    return AssertionError("${failures.size} stops went wrong:\n$lines", failures.first().second)
        .also { all -> failures.drop(1).forEach { all.addSuppressed(it.second) } }
}

private const val MOST_STEPS = 300
