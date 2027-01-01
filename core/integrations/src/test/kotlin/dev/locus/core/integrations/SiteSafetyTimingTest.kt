package dev.locus.core.integrations

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Crafted text can't make the deploy guard rescan (#685). That each of its patterns is linear is counted in core/agent's
 * SecretScrubberTimingTest, which also explains the measuring; this is the rest of the guard's work, on the same texts.
 */
class SiteSafetyTimingTest {
    private val units = listOf(
        "The quick brown fox jumps over the lazy dog. ", "eyJaaaaaaaa-", "-----BEGIN PRIVATE KEY-----\n", "-----BEGIN ",
        "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\n", "DB_", "token", "password=", "password=\$", "token: String, ",
        "secretaccesskey=", "sessionToken:", "aB3dE5gH7j", "aB3+/=", "-a", " ", "bearer ", "basic password: ", "bearer token: ",
        "1234567890:", "a-a-", "x://a:",
    )

    private fun repeatTo(unit: String) = unit.repeat(SIZE / unit.length + 1).take(SIZE)

    private val adversarial = units.associateWith(::repeatTo) + ("key body lines" to "-----BEGIN PRIVATE KEY-----\n" + repeatTo("a\n"))

    @Test
    fun `scanning crafted text takes time in line with its length`() =
        assertEquals(emptySet(), adversarial.filterValues(::rescans).keys)

    private fun rescans(text: String): Boolean {
        val quarter = text.take(text.length / SMALLER)
        var whole = Long.MAX_VALUE
        var part = Long.MAX_VALUE
        repeat(MOST_TURNS) {
            part = minOf(part, processorTime(quarter))
            whole = minOf(whole, processorTime(text))
            if (whole <= GROWTH * part) return false
        }
        return true
    }

    private fun processorTime(text: String): Long {
        val thread = ManagementFactory.getThreadMXBean()
        val started = thread.currentThreadCpuTime
        SiteSafety.tokenAt(text)
        return thread.currentThreadCpuTime - started
    }

    private companion object {
        const val SIZE = 200_000

        /** How much smaller the text is that each is compared with. */
        const val SMALLER = 4

        /** Between a linear scan's 4 and a quadratic one's 16. */
        const val GROWTH = 8L
        const val MOST_TURNS = 25
    }
}
