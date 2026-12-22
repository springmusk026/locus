package dev.locus.core.model

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** [SplitSecrets]: a secret split by invisible characters is found on a cleaned copy and replaced in the original (#836). */
class SplitSecretsTest {
    @Test
    fun `text without invisible characters comes back as it is`() {
        val text = "plain fake-value-123 text"
        assertSame(text, SplitSecrets.values(text, listOf("fake-value-123"), "[secret]", 4))
        assertSame(text, SplitSecrets.pattern(text, Regex("fake"), 0, "[x]"))
        assertFalse(SplitSecrets.hasInvisible("می خواهم 👨 é"))
        assertTrue(SplitSecrets.hasInvisible("a\u200Cb"))
    }

    @Test
    fun `only the split value's range changes, every other character stays`() {
        val text = "\u200Bstart می\u200Cخواهم fake\u200B-value-123 क्\u200Dष end\u2060"
        assertEquals("\u200Bstart می\u200Cخواهم [secret] क्\u200Dष end\u2060", SplitSecrets.values(text, listOf("fake-value-123"), "[secret]", 4))
    }

    @Test
    fun `the longest value goes first and a shorter one inside it is left to it`() {
        val text = "a fake\u200B-value-123-long b fake-val\u200Bue-123 c"
        assertEquals("a [L] b [L] c", SplitSecrets.values(text, listOf("fake-value-123", "fake-value-123-long"), "[L]", 4))
    }

    @Test
    fun `surrogate pairs stay whole around a match`() {
        val text = "\uD83D\uDE00fake\uDB40\uDC41-value\uD83D\uDE00"
        assertEquals("\uD83D\uDE00[s]\uD83D\uDE00", SplitSecrets.values(text, listOf("fake-value"), "[s]", 4))
    }

    @Test
    fun `a value shorter than the minimum once visible is skipped`() {
        assertEquals("ab\u200Bc", SplitSecrets.values("ab\u200Bc", listOf("a\u200B\u200B\u200Bbc"), "[s]", 4))
    }

    @Test
    fun `a value that holds an invisible character matches text without it`() {
        assertEquals("x [s] y", SplitSecrets.values("x fake-value y", listOf("fake\u200D-value"), "[s]", 4))
    }

    @Test
    fun `a pattern keeps its groups up to keep, and an unsplit match is left to the caller`() {
        val p = Regex("(key)(=)[a-z0-9]{6,}")
        assertEquals("ke\u200By=[s] key=abcdef12", SplitSecrets.pattern("ke\u200By=abc\u200Bdef12 key=abcdef12", p, 2, "[s]"))
        assertEquals("[s] x", SplitSecrets.pattern("ke\u00ADy=abcdef12 x", p, 0, "[s]"))
    }
}
