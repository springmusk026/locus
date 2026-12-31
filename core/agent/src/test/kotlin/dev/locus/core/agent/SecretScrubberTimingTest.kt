package dev.locus.core.agent

import dev.locus.core.agent.integrations.SiteSafety
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Crafted text can't make the scrubber rescan (#685): every pattern is linear, so 200 KB of the worst input for each
 * costs a few milliseconds, and long keys don't overflow a small thread stack.
 */
class SecretScrubberTimingTest {
    private val scrubber = SecretScrubber()

    /** The Activity log's redactor runs the scrubber and its own URL and query patterns on every argument. */
    private val audit = AuditRedactor()

    private fun repeatTo(unit: String, length: Int = SIZE) = buildString(length) { while (this.length < length) append(unit) }.take(length)

    /** The worst case of each pattern, old and new: runs with no end, names repeated, starts repeated. */
    private val adversarial = mapOf(
        FLOOR to repeatTo("The quick brown fox jumps over the lazy dog. "),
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

    @Test
    fun `200 KB of crafted text is scrubbed in well under a second`() {
        // Warmed up on a slice of every input, so the JIT has compiled the matcher before anything is timed.
        for (text in adversarial.values) {
            runCatching {
                scrubber.scrub(text.take(WARM_UP))
                audit.text(text.take(WARM_UP))
                SiteSafety.tokenAt(text.take(WARM_UP))
            }
        }
        // Shared CI runners are several times slower than a laptop: each input is held to a multiple of plain prose's
        // time on the same machine, never less than LIMIT_MS. The quadratic inputs took 50x the floor and more (#685). One
        // over the limit is only slow when it also grows faster than its text: a busy machine alone can pass a fixed time.
        val floor = millis { scrubber.scrub(adversarial.getValue(FLOOR)) }.coerceAtLeast(1)
        val limit = maxOf(LIMIT_MS, floor * FLOOR_FACTOR)
        val report = StringBuilder("limit $limit ms (plain prose $floor ms)\n")
        val slow = mutableListOf<String>()
        for ((name, text) in adversarial) {
            // A pattern that recurses per repetition overflows the stack instead of finishing: reported, not thrown.
            val times = runCatching { millis { scrubber.scrub(text) } to maxOf(millis { SiteSafety.tokenAt(text) }, millis { audit.text(text) }) }
            val (scrub, site) = times.getOrDefault(Long.MAX_VALUE to Long.MAX_VALUE)
            report.append(times.fold({ "$name: scrub $scrub ms, deploy guard / Activity log $site ms\n" }, { "$name: ${it::class.simpleName}\n" }))
            if (maxOf(scrub, site) >= limit && (times.isFailure || rescans(text))) slow += name
        }
        // Every time is reported before any is checked, so a slow run shows them all.
        println("SecretScrubber timings (200 KB each):\n$report")
        assertTrue(slow.isEmpty(), "too slow: $slow\n$report")
    }

    /** Four times the text takes a linear pattern about four times as long, and one that rescans sixteen times. */
    private fun rescans(text: String): Boolean =
        grows(text) { scrubber.scrub(it) } || grows(text) { SiteSafety.tokenAt(it) } || grows(text) { audit.text(it) }

    private fun grows(text: String, work: (String) -> Unit): Boolean {
        fun nanos(input: String): Long = System.nanoTime().let { started ->
            work(input)
            System.nanoTime() - started
        }
        val quarter = text.take(text.length / 4)
        // Compiled before anything counts, and measured in turns, so both sizes meet the same machine.
        repeat(RETRIES) { work(quarter) }
        // A busy machine can slow all of the first turns: what still looks slow is measured on, and rescans every time.
        val times = mutableListOf<Pair<Long, Long>>()
        fun slow() = times.minOf { it.first } > GROWTH * times.minOf { it.second }
        while (times.size < RETRIES || times.size < MOST_RETRIES && slow()) times += nanos(text) to nanos(quarter)
        return slow()
    }

    @Test
    fun `text that takes a pattern quadratic time is told from text that is only long`() {
        // No digit ever follows, so every start reads to the end of the text.
        val quadratic = Regex("a+[0-9]")
        val text = "a".repeat(QUADRATIC_SIZE)
        assertTrue(grows(text) { quadratic.find(it) })
        assertFalse(grows(repeatTo("basic password: ")) { scrubber.scrub(it) })
    }

    private inline fun millis(block: () -> Unit): Long {
        val started = System.nanoTime()
        block()
        return (System.nanoTime() - started) / 1_000_000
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
        const val WARM_UP = 20_000
        const val LIMIT_MS = 500L
        const val FLOOR_FACTOR = 10L

        /** Between a linear pattern's 4 and a quadratic one's 16. */
        const val GROWTH = 8L
        const val RETRIES = 5
        const val MOST_RETRIES = 25
        const val QUADRATIC_SIZE = 8_000
        const val FLOOR = "plain prose (the floor)"
        const val SMALL_STACK = 256L * 1024
    }
}
