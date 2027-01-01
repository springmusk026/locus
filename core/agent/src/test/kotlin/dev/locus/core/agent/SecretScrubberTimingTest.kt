package dev.locus.core.agent

import dev.locus.core.agent.integrations.SiteSafety
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Crafted text can't make the scrubber rescan (#685): every pattern is linear on the worst input for each, and long keys
 * don't overflow a small thread stack.
 */
class SecretScrubberTimingTest {
    private val scrubber = SecretScrubber()

    /** The Activity log's redactor runs the scrubber and its own URL and query patterns on every argument. */
    private val audit = AuditRedactor()

    private fun repeatTo(unit: String, length: Int = SIZE) = buildString(length) { while (this.length < length) append(unit) }.take(length)

    /** The worst case of each pattern, old and new: runs with no end, names repeated, starts repeated. */
    private val adversarial = mapOf(
        "plain prose" to repeatTo("The quick brown fox jumps over the lazy dog. "),
        "JWT start without dots" to repeatTo("eyJaaaaaaaa-"),
        "BEGIN without END" to repeatTo("-----BEGIN PRIVATE KEY-----\n"),
        "BEGIN alone" to repeatTo("-----BEGIN "),
        "RSA BEGIN without END" to repeatTo("-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\n"),
        "env prefix" to repeatTo("DB_"),
        "label run" to repeatTo("token"),
        "label assignment" to repeatTo("password="),
        "label and placeholder" to repeatTo("password=\$"),
        "label and type" to repeatTo("token: String, "),
        "AWS label run" to repeatTo("secretaccesskey="),
        "session token label run" to repeatTo("sessionToken:"),
        "alphanumeric run" to repeatTo("aB3dE5gH7j"),
        "base64 run" to repeatTo("aB3+/="),
        "dashes" to repeatTo("-a"),
        "spaces" to repeatTo(" "),
        "bearer" to repeatTo("bearer "),
        "scheme and label run" to repeatTo("basic password: "),
        "scheme and token label run" to repeatTo("bearer token: "),
        "Telegram digits" to repeatTo("1234567890:"),
        "key body lines" to "-----BEGIN PRIVATE KEY-----\n" + repeatTo("a\n"),
        "URL schemes without ://" to repeatTo("a-a-"),
        "URL userinfo without @" to repeatTo("x://a:"),
    )

    /** Every pattern the scrubber, the deploy guard and the Activity log run. */
    private val patterns = (SecretScrubber.RULES + SiteSafety.FILE_SHAPES + AuditRedactor.QUERY_SECRET + AuditRedactor.URL_PASSWORD).distinctBy { it.pattern }

    /**
     * Counted, not timed: how often a pattern reads a character is the same on every machine, however busy. Four times the
     * text takes a linear pattern about four times the reads, and one that rescans sixteen times.
     */
    @Test
    fun `no pattern rescans crafted text`() {
        val slow = adversarial.flatMap { (name, text) ->
            patterns.mapNotNull { pattern ->
                // A pattern that recurses per repetition overflows the stack instead of finishing: reported, not thrown.
                val growth = runCatching { growth(text, pattern) }
                "$name: ${growth.getOrElse { it::class.simpleName }} times the reads in ${pattern.pattern.take(PATTERN_SHOWN)}".takeIf { growth.isFailure || growth.getOrThrow() > GROWTH }
            }
        }
        assertEquals(emptyList(), slow)
    }

    private fun growth(text: String, pattern: Regex): Long =
        reads(text, pattern) / reads(text.take(text.length / SMALLER), pattern).coerceAtLeast(1)

    /** How many characters [pattern] reads to find all its matches in [text]. */
    private fun reads(text: String, pattern: Regex): Long {
        var reads = 0L
        val counted = object : CharSequence by text {
            override fun get(index: Int): Char = text[index].also { reads++ }
            override fun toString() = text
        }
        pattern.findAll(counted).count()
        return reads
    }

    /**
     * The rest of the work (the guard, split keys, replacing) has no characters to count, so it takes the thread's own
     * processor time, which doesn't run while other programs have the processor. What looks slow is measured again.
     */
    @Test
    fun `scrubbing crafted text takes time in line with its length`() {
        val works = mapOf<String, (String) -> Any?>("scrub" to scrubber::scrub, "deploy guard" to SiteSafety::tokenAt, "Activity log" to audit::text)
        val slow = adversarial.flatMap { (name, text) -> works.filterValues { work -> rescans(text) { processorTime { work(it) } } }.keys.map { "$name: $it" } }
        assertEquals(emptyList(), slow)
    }

    /** Whether [cost] grows faster than the text it is asked about. */
    private fun rescans(text: String, cost: (String) -> Long): Boolean {
        val quarter = text.take(text.length / SMALLER)
        var whole = Long.MAX_VALUE
        var part = Long.MAX_VALUE
        repeat(MOST_TURNS) {
            part = minOf(part, cost(quarter))
            whole = minOf(whole, cost(text))
            if (whole <= GROWTH * part) return false
        }
        return true
    }

    private fun processorTime(block: () -> Unit): Long {
        val thread = ManagementFactory.getThreadMXBean()
        val started = thread.currentThreadCpuTime
        block()
        return thread.currentThreadCpuTime - started
    }

    @Test
    fun `a pattern that rescans is told from one that only reads a long text`() {
        // No digit ever follows, so every start reads to the end of the text.
        val quadratic = Regex("a+[0-9]")
        val text = "a".repeat(QUADRATIC_SIZE)
        assertTrue(growth(text, quadratic) > GROWTH)
        // Counted here too: on cold code or a busy machine, times alone can make the short text look slow.
        assertTrue(rescans(text) { reads(it, quadratic) })
        assertFalse(rescans(text) { it.length.toLong() })
        assertTrue(growth(text, Regex("(?<!a)a++[0-9]")) <= GROWTH)
    }

    @Test
    fun `a 16 KB key and a 200 KB block are removed whole on a small stack`() {
        val line = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQDfakefakefake01"
        val body16k = repeatTo("$line\n", 16 * 1024)
        val body200k = repeatTo("$line\n", SIZE)
        val encrypted = "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,0123456789ABCDEF0123456789ABCDEF\n\n" +
            body16k + "\n-----END RSA PRIVATE KEY-----"
        val outs = arrayOfNulls<String>(4)
        var failure: Throwable? = null
        val thread = Thread(null, {
            try {
                outs[0] = scrubber.scrub("a -----BEGIN PRIVATE KEY-----\n$body16k\n-----END PRIVATE KEY----- b")
                outs[1] = scrubber.scrub("a -----BEGIN PRIVATE KEY-----\n$body200k\n-----END PRIVATE KEY----- b")
                outs[2] = scrubber.scrub("a $encrypted b")
                // Cut off: no END, and as a JSON string shows it.
                outs[3] = scrubber.scrub("{\"k\":\"-----BEGIN PRIVATE KEY-----\\n" + body200k.trimEnd().replace("\n", "\\n"))
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                failure = e
            }
        }, "small-stack", SMALL_STACK)
        thread.start()
        thread.join()
        failure?.let { throw AssertionError("scrubbing failed on a small stack", it) }
        assertEquals("a ${SecretScrubber.SECRET} b", outs[0])
        assertEquals("a ${SecretScrubber.SECRET} b", outs[1])
        assertEquals("a ${SecretScrubber.SECRET} b", outs[2])
        assertEquals("{\"k\":\"${SecretScrubber.SECRET}", outs[3])
    }

    @Test
    fun `a cut-off encrypted key loses its headers and body`() {
        val text = "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,0123ABCD\n\nMIIEvQIBADANBgkqhkiG9w0BAQEF\nAASCBKcwggSjAgEAAoIBAQDfake"
        val out = scrubber.scrub("log: $text")
        assertEquals("log: ${SecretScrubber.SECRET}", out)
        assertFalse("MIIE" in out)
    }

    @Test
    fun `JWTs are still found where they start, and SiteSafety still tells a service-role key`() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9" + ".eyJzdWIiOiIxMjM0NTY3ODkwIn0" + ".SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV"
        for (around in listOf("Bearer-less $jwt.", "token=\"$jwt\"", "($jwt)", "\n$jwt\n")) {
            assertFalse(jwt in scrubber.scrub(around), around)
        }
        assertTrue(SecretScrubber.JWT.find("x$jwt") == null, "not inside a longer word")
    }

    private companion object {
        const val SIZE = 200_000

        /** How much smaller the text is that each is compared with. */
        const val SMALLER = 4

        /** Between a linear pattern's 4 and a quadratic one's 16. */
        const val GROWTH = 8L
        const val MOST_TURNS = 25
        const val QUADRATIC_SIZE = 8_000
        const val PATTERN_SHOWN = 60
        const val SMALL_STACK = 256L * 1024
    }
}
