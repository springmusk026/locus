package dev.locus.core.agent

import dev.locus.core.model.HiddenText
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A secret split by characters a person can't see is still replaced (#836): the model reads the text with them
 * removed ([HiddenText], [UntrustedContent.wrap]), where the secret is whole again. Every value here is fake.
 */
class SecretScrubberSplitTest {
    private val vaultValue = "fake-vault-Q7x9Lm2Pz"
    private val keyToken = "sk-fakeABCDEFGHIJKLMNOP1234"

    /** U+200B, U+200D, U+2060, U+00AD, a tag character and a variation selector. */
    private val splitters = listOf("\u200B", "\u200D", "\u2060", "\u00AD", String(Character.toChars(0xE0041)), "\uFE0F")

    private fun split(s: String, by: String) = s.substring(0, 7) + by + s.substring(7)

    private val scrubber = SecretScrubber(listOf(vaultValue))

    /** What the model reads: hidden characters stripped, as [UntrustedContent.wrap] does. */
    private fun seen(text: String) = HiddenText.strip(text)

    @Test
    fun `a vault value split by an invisible character is replaced`() {
        for (by in splitters) {
            val out = scrubber.scrub("value: ${split(vaultValue, by)} end")
            assertFalse(vaultValue in seen(out), "U+%04X: %s".format(by.codePointAt(0), out))
            assertTrue(SecretScrubber.SECRET in out, out)
        }
    }

    @Test
    fun `a key-shaped token split by an invisible character is replaced`() {
        for (by in splitters) {
            val out = scrubber.scrub("here ${split(keyToken, by)} there")
            assertFalse(keyToken in seen(out), "U+%04X: %s".format(by.codePointAt(0), out))
            assertEquals("here [secret] there", out)
        }
    }

    @Test
    fun `a labelled credential split inside its name is replaced`() {
        val out = scrubber.scrub("pass\u200Bword=hunter2fake99")
        assertFalse("hunter2fake99" in seen(out), out)
    }

    @Test
    fun `a value next to non-ASCII letters, split by a joiner the stripper keeps, is replaced`() {
        val value = "пароль-фейк-123"
        val s = SecretScrubber(listOf(value))
        // ZWJ between two Cyrillic letters stays after HiddenText.strip, so an exact match never sees the value.
        val text = "ключ: пар\u200Dоль-фейк-123."
        assertTrue("\u200D" in seen(text))
        val out = s.scrub(text)
        assertFalse("пароль-фейк-123" in seen(out).replace("\u200D", ""), out)
        assertEquals("ключ: [secret].", out)
    }

    @Test
    fun `a vault value that itself holds an invisible character is found without it`() {
        val s = SecretScrubber(listOf("fake\u200B-secret-77"))
        assertEquals("is [secret]!", s.scrub("is fake-secret-77!"))
        assertEquals("is [secret]!", s.scrub("is fake\u200B-secret-77!"))
    }

    @Test
    fun `text that needs joiners and selectors is unchanged, next to a secret too`() {
        val persian = "می\u200Cخواهم بروم"
        val hindi = "क्\u200Dष त्\u200Cर"
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        val flag = "\uD83C\uDDEE\uD83C\uDDF7 " + String(Character.toChars(0x1F3F4)) +
            listOf(0xE0067, 0xE0062, 0xE0065, 0xE006E, 0xE0067, 0xE007F).joinToString("") { String(Character.toChars(it)) }
        val heart = "\u2764\uFE0F"
        for (t in listOf(persian, hindi, family, flag, heart)) {
            assertEquals(t, scrubber.scrub(t))
            assertEquals("$t[secret]$t", scrubber.scrub("$t${split(vaultValue, "\u200B")}$t"))
            assertEquals("$t [secret] $t", scrubber.scrub("$t ${split(keyToken, "\u2060")} $t"))
        }
    }

    @Test
    fun `a token split after its pattern's minimum is replaced whole, not just its start`() {
        val long = "sk-fakeABCDEFGHIJKLMNOPQRSTUVWX0123456789"
        assertEquals("a [secret] b", scrubber.scrub("a ${long.take(30)}\u200B${long.drop(30)} b"))
        val jwt = "eyJfakeheader1.eyJfakepayload2.fakesignature3"
        assertEquals("t [secret] u", scrubber.scrub("t ${jwt.take(40)}\u2060${jwt.drop(40)} u"))
        assertEquals("Authorization: Bearer [secret]", scrubber.scrub("Authorization: Bearer abcdefghijklmnop\u200Bqrstuv"))
    }

    @Test
    fun `a shorter vault value doesn't take the start of a longer split one`() {
        val s = SecretScrubber(listOf("fakeAB-12", "fakeAB-12-longer-99"))
        assertEquals("x [secret] y", s.scrub("x fakeAB-12\u200B-longer-99 y"))
    }

    @Test
    fun `text without invisible characters is scrubbed as before`() {
        val text = "Bearer abcdefgh12345 and $vaultValue and password=hunter2xyz and $keyToken."
        assertEquals("Bearer [secret] and [secret] and password=[secret] and [secret].", scrubber.scrub(text))
    }

    @Test
    fun `a megabyte of text with hidden characters is scrubbed, every secret in it`() {
        val line = "می\u200Cخواهم log line 42 \u200B ok, ${split(vaultValue, "\u200B")} and ${split(keyToken, "\u00AD")}\n"
        val text = line.repeat(1_048_576 / line.length + 1)
        val out = scrubber.scrub(text)
        assertFalse(vaultValue in seen(out) || keyToken in seen(out))
        assertEquals(text.length / line.length * 2, Regex.fromLiteral("[secret]").findAll(out).count())
        assertTrue(out.startsWith("می\u200Cخواهم log line 42 \u200B ok, [secret] and [secret]\n"), out.take(80))
    }
}
