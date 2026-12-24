package dev.locus.core.testing

import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/** The helper itself: one that tries nothing, or prints a seed that doesn't repeat the failure, would be worthless. */
class SeededRuleTest {
    private fun numbers(run: SeededRun = SeededRun(), limitSeconds: Long = 60) =
        SeededRule(cases = 200, shorter = ::shorterLists, run = run, limitSeconds = limitSeconds) { r: Random -> List(r.nextInt(40)) { r.nextInt(100) } }

    private fun failure(run: SeededRun = SeededRun(), problem: (List<Int>) -> String?) =
        assertFailsWith<AssertionError> { numbers(run).holds(problem) }.message!!

    @Test
    fun `a rule that holds is tried on every input, the same ones each time`() {
        val (first, second) = List(2) { mutableListOf<List<Int>>().also { seen -> numbers().holds { seen += it; null } } }
        assertEquals(200, first.size)
        assertEquals(first, second)
        assertNotEquals(1, first.distinct().size)
    }

    @Test
    fun `a failure prints the smallest input, and its seed fails again alone`() {
        val rule = { list: List<Int> -> if (list.any { it > 90 } && 7 in list) "a 7 and one over 90" else null }
        val message = failure(problem = rule)
        val smallest = Regex("Smallest input found: \\[(\\d+), (\\d+)]").find(message)!!.groupValues.drop(1).map(String::toInt)
        assertEquals(7, smallest.min())
        val seed = Regex("Seed (\\d+) breaks the rule: a 7 and one over 90").find(message)!!.groupValues[1].toLong()
        assertEquals(message, failure(SeededRun(only = seed), rule))
        var tried = 0
        numbers(SeededRun(only = seed)).holds { tried++; null }
        assertEquals(1, tried)
    }

    @Test
    fun `a failure prints the command that runs its seed again`() {
        val message = failure { "always" }
        assertContains(
            message,
            "Again: LOCUS_SEED=876000 ./gradlew :core:testing:testDebugUnitTest --rerun " +
                "--tests \"dev.locus.core.testing.SeededRuleTest.a failure prints the command that runs its seed again\"",
        )
        assertContains(message, "Smallest input found: []")
    }

    @Test
    fun `an input that throws or never ends breaks the rule`() {
        assertContains(failure { list -> if (3 in list) error("no 3") else null }, "it threw java.lang.IllegalStateException: no 3")
        val never = Object()
        val stuck = assertFailsWith<AssertionError> { numbers(limitSeconds = 1).holds { synchronized(never) { never.wait() }; null } }
        assertContains(stuck.message!!, "still not done after 1 s")
    }

    @Test
    fun `the environment picks one seed or more inputs, and a wrong value isn't ignored`() {
        assertEquals(876_000L until 876_010L, SeededRun.of(emptyMap()).seeds(10))
        assertEquals(876_000L until 876_500L, SeededRun.of(mapOf("LOCUS_SEEDED_TIMES" to "50")).seeds(10))
        assertEquals(5L..5L, SeededRun.of(mapOf("LOCUS_SEED" to "5", "LOCUS_SEEDED_TIMES" to "50")).seeds(10))
        assertFailsWith<IllegalArgumentException> { SeededRun.of(mapOf("LOCUS_SEEDED_TIMES" to "many")) }
        assertFailsWith<IllegalArgumentException> { SeededRun.of(mapOf("LOCUS_SEED" to "x")) }
    }

    @Test
    fun `shorter lists leave out every part, the largest first`() {
        assertEquals(listOf(emptyList(), listOf(3, 4), listOf(1, 2), listOf(2, 3, 4), listOf(1, 3, 4), listOf(1, 2, 4), listOf(1, 2, 3)), shorterLists(listOf(1, 2, 3, 4)).toList())
        assertEquals(emptyList(), shorterLists(emptyList<Int>()).toList())
        assertEquals("\"a\\u200B\\u0022\"", escaped("a\u200B\""))
    }
}
