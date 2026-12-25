package dev.locus.core.testing

import org.junit.Test
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.random.Random

/**
 * Which seeds a [SeededRule] tries. Fixed, so every run tries the same inputs: [FIRST] and the ones after it, as many as the
 * rule asks for. `LOCUS_SEEDED_TIMES=50` tries fifty times as many (the pre-release check), and `LOCUS_SEED=<n>` only that
 * one, as a failure prints it.
 */
class SeededRun(val only: Long? = null, val times: Int = 1) {
    fun seeds(cases: Int): LongRange = if (only != null) only..only else FIRST until FIRST + cases.toLong() * times

    companion object {
        const val FIRST = 876_000L

        fun of(env: Map<String, String>) = SeededRun(
            only = env["LOCUS_SEED"]?.let { requireNotNull(it.toLongOrNull()) { "LOCUS_SEED is not a number: $it" } },
            times = env["LOCUS_SEEDED_TIMES"]?.let { requireNotNull(it.toIntOrNull()?.takeIf { n -> n > 0 }) { "LOCUS_SEEDED_TIMES is not a number above 0: $it" } } ?: 1,
        )
    }
}

/**
 * A rule that must hold for any input (#876), checked on [cases] generated ones, each made by [generate] from a seed of its own.
 *
 * When the rule is broken, [shorter] is asked for smaller versions of the input for as long as one of them breaks it too, and
 * the failure prints the seed, the smallest input found (as [show] writes it), what is wrong with it, and the command that runs
 * that one seed again. An input whose check throws, or takes longer than [limitSeconds], breaks the rule as well. The limit is
 * there for work that never ends, not to measure speed.
 */
class SeededRule<T>(
    private val cases: Int,
    private val shorter: (T) -> Sequence<T>,
    private val show: (T) -> String = { it.toString() },
    private val run: SeededRun = SeededRun.of(System.getenv()),
    private val limitSeconds: Long = LIMIT_SECONDS,
    private val generate: (Random) -> T,
) {
    private class Broken(val why: String, val cause: Throwable? = null, val stuck: Boolean = false)

    /** Checks the rule: [problem] says what is wrong with an input, or null when the rule holds for it. */
    fun holds(problem: (T) -> String?) {
        val seeds = run.seeds(cases)
        val test = testName()
        val worker = Executors.newSingleThreadExecutor { Thread(it, "seeded-rule").apply { isDaemon = true } }
        try {
            for (seed in seeds) {
                val input = generate(Random(seed))
                val broken = worker.tried(input, problem) ?: continue
                throw report(seed, test, worker.smallest(input, broken, problem))
            }
        } finally {
            worker.shutdownNow()
        }
        println("Seeded: ${test?.first?.substringAfterLast('.')}.${test?.second}: ${seeds.count()} inputs from seed ${seeds.first}")
    }

    private fun ExecutorService.tried(input: T, problem: (T) -> String?): Broken? {
        val result = submit<Broken?> {
            // Errors too: a pattern that recurses too deep ends in a StackOverflowError.
            runCatching { problem(input) }.fold({ why -> why?.let { Broken(it) } }, { Broken("it threw $it", it) })
        }
        return try {
            result.get(limitSeconds, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            Broken("it was still not done after $limitSeconds s", stuck = true)
        }
    }

    /** The smallest input found that breaks the rule. One that never ends is left as it is: the worker is still busy with it. */
    private fun ExecutorService.smallest(input: T, broken: Broken, problem: (T) -> String?): Pair<T, Broken> {
        var best = input to broken
        var tries = 0
        while (!best.second.stuck) {
            best = shorter(best.first).takeWhile { tries++ < MOST_TRIES }
                .firstNotNullOfOrNull { smaller -> tried(smaller, problem)?.let { smaller to it } } ?: break
        }
        return best
    }

    private fun report(seed: Long, test: Pair<String, String>?, found: Pair<T, Broken>): AssertionError {
        val name = test?.let { "${it.first}.${it.second}" } ?: "*"
        return AssertionError(
            "Seed $seed breaks the rule: ${found.second.why}\n" +
                "Smallest input found: ${show(found.first)}\n" +
                "Again: LOCUS_SEED=$seed ./gradlew ${module()}:testDebugUnitTest --rerun --tests \"$name\"",
            found.second.cause,
        )
    }

    /** The class and method of the test that is running. */
    private fun testName(): Pair<String, String>? = Thread.currentThread().stackTrace.firstOrNull { frame ->
        runCatching { Class.forName(frame.className).methods.any { it.name == frame.methodName && it.isAnnotationPresent(Test::class.java) } }.getOrDefault(false)
    }?.let { it.className to it.methodName }

    /** The Gradle path of the module under test: Gradle runs a module's tests in its folder. */
    private fun module(): String {
        val here = File("").absoluteFile
        val root = generateSequence(here) { it.parentFile }.firstOrNull { File(it, "settings.gradle.kts").isFile } ?: return ""
        return here.relativeTo(root).invariantSeparatorsPath.split('/').filter { it.isNotEmpty() }.joinToString("") { ":$it" }
    }

    private companion object {
        const val LIMIT_SECONDS = 60L
        const val MOST_TRIES = 5_000
    }
}

/** [list] with a part left out: all of it, then each half, each quarter, down to each single element. */
fun <E> shorterLists(list: List<E>): Sequence<List<E>> = generateSequence(list.size) { it / 2 }.takeWhile { it > 0 }.flatMap { size ->
    (list.indices step size).asSequence().map { at -> list.subList(0, at) + list.subList(minOf(at + size, list.size), list.size) }
}

/** [text] as printable ASCII: every other character as its UTF-16 escape, so an invisible one shows. */
fun escaped(text: String): String = buildString {
    append('"')
    for (c in text) if (c in ' '..'~' && c != '"' && c != '\\') append(c) else append("\\u%04X".format(c.code))
    append('"')
}
