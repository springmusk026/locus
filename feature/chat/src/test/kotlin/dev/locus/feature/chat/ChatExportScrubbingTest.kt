package dev.locus.feature.chat

import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import org.junit.Test
import java.time.ZoneOffset
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Share chat, Save to workspace and Share reply scrub as strongly as every other scrubber (#683): credentials by their
 * names (AWS, `password=`, `DB_PASSWORD=`), not only the shapes of known tokens, and in linear time (#685).
 */
class ChatExportScrubbingTest {
    private fun msg(id: String, role: Role, vararg parts: Part) = Message(id, "c", role, parts.toList(), 0)

    // Built from pieces so a secret scanner doesn't flag the test file.
    private val awsSecret = "wJalrXUtnFEMI/K7MDENG/" + "bPxRfiCYFAKEFAKEKEY"
    private val leaked = listOf(awsSecret, "hunter2hunter2", "s3cr3t-db-pass")
    private val pasted = "Here's my config:\n\n```\naws_secret_access_key = $awsSecret\n{\"secretAccessKey\":\"$awsSecret\"}\n" +
        "password=hunter2hunter2\nDB_PASSWORD=s3cr3t-db-pass\n```"

    @Test
    fun `an exported chat holds no AWS secret, password or env value`() {
        val md = ChatExport.markdown(
            "Config",
            1_793_448_000_000,
            transcriptItems(listOf(msg("u1", Role.USER, Part.Text(pasted)), msg("a1", Role.ASSISTANT, Part.Text("Thanks. Rotate DB_PASSWORD=s3cr3t-db-pass soon.")))),
            ZoneOffset.UTC,
        )
        for (s in leaked) assertFalse(s in md, "$s left in: $md")
        assertTrue("DB_PASSWORD=[redacted]" in md && "aws_secret_access_key = [redacted]" in md, md)
        assertFalse("[secret]" in md, "the export says [redacted]: $md")
    }

    @Test
    fun `a shared reply holds none of them either`() {
        val out = ReplyShare.markdown(pasted)
        for (s in leaked) assertFalse(s in out, "$s left in: $out")
        val picture = ReplyShare.forImage(pasted) { "" }
        for (s in leaked) assertFalse(s in picture, "$s left in the picture: $picture")
    }

    @Test
    fun `a private key keeps its BEGIN line in an export`() {
        val key = "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,0123ABCD\n\nMIIEvQIBADANBgkqhkiG9w0BAQEF\n-----END RSA PRIVATE KEY-----"
        val out = ChatExport.redactTokens("key:\n$key\nend")
        assertTrue(out == "key:\n-----BEGIN RSA PRIVATE KEY-----[redacted]\nend", out)
    }

    @Test
    fun `200 KB of crafted text is redacted in well under a second`() {
        fun repeatTo(unit: String) = buildString(SIZE) { while (length < SIZE) append(unit) }.take(SIZE)
        val inputs = mapOf(
            FLOOR to repeatTo("The quick brown fox jumps over the lazy dog. "),
            "JWT start without dots" to repeatTo("eyJaaaaaaaa-"),
            "BEGIN without END" to repeatTo("-----BEGIN PRIVATE KEY-----\n"),
            "BEGIN alone" to repeatTo("-----BEGIN "),
            "env prefix" to repeatTo("DB_"),
            "label run" to repeatTo("token"),
            "label assignment" to repeatTo("password="),
            "alphanumeric run" to repeatTo("aB3dE5gH7j"),
            "bearer" to repeatTo("bearer "),
            "xoxo" to repeatTo("xoxo-"),
        )
        // Warmed up on a slice of every input, so the JIT has compiled the patterns before anything is timed.
        for (text in inputs.values) ChatExport.redactTokens(text.take(WARM_UP))
        // Shared CI runners are several times slower than a laptop: each input is held to a multiple of plain prose's
        // time on the same machine, never less than LIMIT_MS. A quadratic pattern takes 50x the floor and more (#685).
        // The floor is the best of a few runs, and an input over the limit gets more tries: one GC pause or busy
        // moment doesn't fail the test, while a quadratic input is slow on every try.
        val floor = (1..RUNS).minOf { millis { ChatExport.redactTokens(inputs.getValue(FLOOR)) } }.coerceAtLeast(1)
        val limit = maxOf(LIMIT_MS, floor * FLOOR_FACTOR)
        val report = StringBuilder("limit $limit ms (plain prose $floor ms)\n")
        val slow = mutableListOf<String>()
        for ((name, text) in inputs) {
            val ms = bestOf(limit) { ChatExport.redactTokens(text) }
            report.append("$name: $ms ms\n")
            if (ms >= limit) slow += name
        }
        // Every time is reported before any is checked, so a slow run shows them all.
        println("ChatExport.redactTokens timings (200 KB each):\n$report")
        assertTrue(slow.isEmpty(), "too slow: $slow\n$report")
    }

    private inline fun millis(block: () -> Unit): Long {
        val started = System.nanoTime()
        block()
        return (System.nanoTime() - started) / 1_000_000
    }

    /** The fastest of up to [RUNS] runs of [block], stopping at the first under [limit]. */
    private inline fun bestOf(limit: Long, block: () -> Unit): Long {
        var best = Long.MAX_VALUE
        repeat(RUNS) { if (best >= limit) best = minOf(best, millis(block)) }
        return best
    }

    private companion object {
        const val RUNS = 3
        const val SIZE = 200_000
        const val WARM_UP = 20_000
        const val LIMIT_MS = 500L
        const val FLOOR_FACTOR = 10L
        const val FLOOR = "plain prose (the floor)"
    }
}
