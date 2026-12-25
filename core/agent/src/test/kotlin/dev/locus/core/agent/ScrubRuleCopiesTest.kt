package dev.locus.core.agent

import dev.locus.core.model.SplitSecrets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * How often a rule copies its text. On Android every new matcher, every `region()` and every `find(from)` copies its whole
 * input to native memory, so a rule may do that to the whole text once, however many matches it has. Every value here is fake.
 */
class ScrubRuleCopiesTest {
    /**
     * A text that counts how often Android would copy it whole ([whole]), and the chars taken from it in pieces ([pieces]).
     * The desktop's matcher asks for the input's length each time it is set to an input or a region of it.
     */
    private class Counted(private val text: String) : CharSequence {
        var whole = 0
        var pieces = 0L

        override val length: Int
            get() {
                val callers = StackWalker.getInstance().walk { frames -> frames.skip(1).limit(3).map { it.className + "." + it.methodName }.toList() }
                if (callers.any { it in COPIES }) whole++
                return text.length
            }

        override fun get(index: Int): Char = text[index]

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
            pieces += endIndex - startIndex
            return text.substring(startIndex, endIndex)
        }

        override fun toString(): String {
            whole++
            return text
        }
    }

    private val rules = SecretScrubber().patterns.filterIsInstance<NamedValueRule>()

    @Test
    fun `the count sees each matcher, region and find from a place`() {
        val text = Counted("a b c")
        val matcher = Regex("[a-c]").toPattern().matcher(text)
        while (matcher.find()) matcher.group()
        val once = text.whole
        assertTrue(once > 0)
        matcher.region(1, 2)
        assertTrue(text.whole > once, "region")
        val regions = text.whole
        matcher.find(2)
        assertTrue(text.whole > regions, "find from a place")
        val each = Counted("a b c")
        assertEquals(3, Regex("[a-c]").findAll(each).count())
        assertTrue(each.whole >= 3 * once, "a matcher per match")
    }

    @Test
    fun `a rule copies a text with many matches once`() {
        for (unit in UNITS) {
            for (rule in rules) {
                val few = Counted(unit.repeat(MANY))
                val many = Counted(unit.repeat(2 * MANY))
                val found = rule.found(few).size
                assertEquals(2 * found, rule.found(many).size, unit)
                assertEquals(1, few.whole, unit)
                assertEquals(1, many.whole, unit)
                // Twice the text, twice the pieces: no piece grows with the text.
                assertTrue(many.pieces <= 2 * few.pieces + SLACK, "$unit: ${few.pieces} chars in pieces, then ${many.pieces}")
                assertTrue(many.pieces <= 2L * MANY * MOST_PER_MATCH, "$unit: ${many.pieces} chars in pieces")
            }
            assertTrue(rules.any { it.found(unit.repeat(MANY)).size >= MANY }, "$unit isn't found")
        }
    }

    @Test
    fun `split matches are found with one copy too`() {
        val text = Counted("password=hunter2hunter2 ".repeat(MANY))
        assertEquals(MANY, SplitSecrets.matches(text, SecretScrubber.CREDENTIAL, 2).size)
        assertEquals(1, text.whole)
    }

    @Test
    fun `a long value is read in pieces that add up to a few times its length`() {
        val value = "a1/password=".repeat(20_000)
        val text = Counted("token=$value;\nsecret:\n  password: hunter2hunter2")
        assertEquals(2, rules.last().found(text).size)
        assertEquals(1, text.whole)
        assertTrue(text.pieces <= 4L * value.length, "${text.pieces} chars in pieces")
    }

    private companion object {
        val COPIES = setOf("java.util.regex.Matcher.reset", "java.util.regex.Matcher.region", "java.util.regex.Matcher.<init>")
        const val MANY = 500
        const val SLACK = 20_000L
        const val MOST_PER_MATCH = 12_000L

        /** Each is a match of at least one rule: plain, after a scheme, under another name, on one line with one. */
        val UNITS = listOf(
            "token=abc123def456\n",
            "Authorization: Bearer abcdefgh12345678\n",
            "basic password: hunter2hunter2\n",
            "secret:\n  password: hunter2hunter2\n",
            "secret: password: hunter2hunter2\n",
            "secret: {password: hunter2hunter2, user: bob}\n",
        )
    }
}
