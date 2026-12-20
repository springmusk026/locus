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
            "plain prose (the floor)" to repeatTo("The quick brown fox jumps over the lazy dog. "),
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
        for (text in inputs.values) ChatExport.redactTokens(text.take(WARM_UP))
        val report = StringBuilder()
        val slow = mutableListOf<String>()
        for ((name, text) in inputs) {
            val started = System.nanoTime()
            ChatExport.redactTokens(text)
            val ms = (System.nanoTime() - started) / 1_000_000
            report.append("$name: $ms ms\n")
            if (ms >= LIMIT_MS) slow += name
        }
        // Every time is reported before any is checked, so a slow run shows them all.
        println("ChatExport.redactTokens timings (200 KB each):\n$report")
        assertTrue(slow.isEmpty(), "too slow: $slow\n$report")
    }

    private companion object {
        const val SIZE = 200_000
        const val WARM_UP = 20_000
        const val LIMIT_MS = 500L
    }
}
