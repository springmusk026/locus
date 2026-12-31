package dev.locus.core.model

/**
 * What the test runners in one command's output counted: [passed] and [failed] over all their tallies (cargo prints one for
 * the unit tests and one for the doc tests, npm one per workspace). Null: it can't be said, because a runner counts only
 * the other, the output was cut, or tallies may count the same tests twice. [text]: the runner's own words, or the sum.
 * [anyFailed]: one of them counted a failure, also where the number can't be said.
 */
data class TestTally(val passed: Int?, val failed: Int?, val text: String?, val anyFailed: Boolean)

/** Reads [TestTally] from output lines. Pure text work, for [Verification]. */
internal object TestTallies {
    private class Line(val raw: String, val text: String, val passed: Int?, val failed: Int?) {
        val empty: Boolean get() = passed == 0 && failed == 0
    }

    private val PYTEST = Regex("^=+ (.*\\b(?:passed|failed|error|errors|skipped)\\b.*?)(?: in [\\d.]+s.*)? =+$")
    private val JEST = Regex("^Tests:?\\s+(.*\\b(?:passed|failed)\\b.*)$")
    private val CARGO = Regex("^test result: \\w+\\. (.*?)(?:; finished in .*)?$")
    private val GRADLE = Regex("^(\\d+ tests? completed, (\\d+) failed.*)$")
    private val MAVEN = Regex("^(?:\\[\\w+\\] )?(Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+))$")
    private val DOTNET = Regex("^(?:Passed|Failed)!\\s+-\\s+(.*)$")
    private val UNITTEST = Regex("^Ran (\\d+) tests? in [\\d.]+s$")
    private val UNITTEST_FAILED = Regex("^FAILED \\((.*)\\)$")
    private val PASSED = Regex("\\b(\\d+) passed\\b|\\bPassed:\\s*(\\d+)")
    private val FAILED = Regex("\\b(\\d+) (?:failed|errors?)\\b|\\bFailed:\\s*(\\d+)")
    private val COUNTED = Regex("=(\\d+)")

    /** Runners that end with one total, so it stands even when the start of their output was cut. */
    private val ONE_TOTAL = setOf("pytest", "jest", "vitest", "unittest")

    /**
     * The tally in [lines] (without colour codes) of [tool]; null when there's none. [steps]: how many test commands ran in
     * the one line: several may run the same tests again. [cut]: some of the output is missing.
     */
    fun read(lines: List<String>, tool: String, steps: Int, cut: Boolean): TestTally? {
        val found = lines.mapNotNull { line(it.trim(), lines) }
        // cargo's doc tests are often "0 passed; 0 failed": they add nothing.
        val counted = found.filterNot { it.empty }.ifEmpty { found.takeLast(1) }
        val last = counted.lastOrNull() ?: return null
        val anyFailed = counted.any { (it.failed ?: 0) > 0 }
        val twice = counted.size > 1 && (steps > 1 || counted.map { it.raw }.distinct().size < counted.size)
        return when {
            twice || cut && counted.size > 1 -> TestTally(null, null, null, anyFailed)
            cut && tool !in ONE_TOTAL -> TestTally(null, null, last.text, anyFailed)
            counted.size == 1 -> TestTally(last.passed, last.failed, last.text, anyFailed)
            else -> sum(counted, anyFailed)
        }
    }

    private fun sum(all: List<Line>, anyFailed: Boolean): TestTally {
        val passed = total(all.map { it.passed })
        val failed = total(all.map { it.failed })
        val words = listOfNotNull(failed?.takeIf { it > 0 }?.let { "$it failed" }, passed?.let { "$it passed" })
        return TestTally(passed, failed, words.joinToString(", ").ifEmpty { null }, anyFailed)
    }

    private fun total(counts: List<Int?>): Int? = if (counts.any { it == null }) null else counts.sumOf { it ?: 0 }

    private fun line(raw: String, lines: List<String>): Line? {
        val worded = listOf(PYTEST, JEST, CARGO, DOTNET).firstNotNullOfOrNull { it.matchEntire(raw) }?.groupValues?.get(1)?.trim()
        return if (worded != null) Line(raw, worded, count(PASSED, worded), count(FAILED, worded)) else counted(raw, lines)
    }

    private fun counted(raw: String, lines: List<String>): Line? =
        // Gradle only says how many ran when some failed, and never how many passed.
        GRADLE.matchEntire(raw)?.let { Line(raw, it.groupValues[1], null, it.groupValues[2].toIntOrNull()) }
            ?: MAVEN.matchEntire(raw)?.let { m ->
                // How many ran, then the failures, errors and skipped ones among them.
                val counts = m.groupValues.drop(2).map { it.toIntOrNull() ?: 0 }
                Line(raw, m.groupValues[1], counts.first() - counts.drop(1).sum(), counts.drop(1).dropLast(1).sum())
            }
            ?: unittest(raw, lines)

    private fun unittest(raw: String, lines: List<String>): Line? =
        UNITTEST.matchEntire(raw)?.let { m ->
            // "OK" on its own: all of them passed, none skipped.
            val ok = lines.any { it.trim() == "OK" }
            val wrong = lines.firstNotNullOfOrNull { UNITTEST_FAILED.matchEntire(it.trim()) }?.groupValues?.get(1)?.let { count(COUNTED, it) }
            Line(raw, raw, m.groupValues[1].toIntOrNull()?.takeIf { ok }, if (ok) 0 else wrong)
        }

    private fun count(what: Regex, text: String): Int = what.findAll(text).sumOf { m -> m.groupValues.drop(1).firstNotNullOfOrNull { it.toIntOrNull() } ?: 0 }
}
