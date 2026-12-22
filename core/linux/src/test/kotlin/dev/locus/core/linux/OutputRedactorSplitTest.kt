package dev.locus.core.linux

import org.junit.Test
import kotlin.test.assertEquals

/**
 * Command output with a server's secret split by an invisible character (#836): the secret is replaced, and every
 * other character, invisible ones and scripts that need joiners included, stays as the command printed it.
 */
class OutputRedactorSplitTest {
    private val value = "fake-env-K3y9Wq"
    private val r = OutputRedactor().apply { register("files", listOf(value)) }

    @Test
    fun `a value split by an invisible character is replaced, the rest left as printed`() {
        val splitters = listOf("\u200B", "\u200D", "\u2060", "\u00AD", String(Character.toChars(0xE0041)), "\uFE0F")
        for (by in splitters) {
            val out = r.scrub("a\u200Bb TOKEN=fake-en${by}v-K3y9Wq\n")
            assertEquals("a\u200Bb TOKEN=[secret]\n", out, "U+%04X".format(by.codePointAt(0)))
        }
    }

    @Test
    fun `Persian, Hindi and emoji output is unchanged, next to a secret too`() {
        val texts = listOf("می\u200Cخواهم", "क्\u200Dष", "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67", "\uD83C\uDDEE\uD83C\uDDF7")
        for (t in texts) {
            assertEquals(t, r.scrub(t))
            assertEquals("$t[secret]$t", r.scrub("${t}fake-env\u200B-K3y9Wq$t"))
        }
    }

    @Test
    fun `megabytes of output with a split value in every line`() {
        val line = "ls: می\u200Cخواهم fake\u2060-env-K3y9Wq done\n"
        val text = line.repeat(2_000_000 / line.length)
        assertEquals("ls: می\u200Cخواهم [secret] done\n".repeat(2_000_000 / line.length), r.scrub(text))
    }

    @Test
    fun `a shorter value doesn't take the start of a longer split one`() {
        val two = OutputRedactor().apply { register("a", listOf("fakeK3-99")); register("b", listOf("fakeK3-99-longer")) }
        assertEquals("x [secret] y", two.scrub("x fakeK3-99\u200B-longer y"))
    }
}
