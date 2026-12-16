package dev.locus.core.data.report

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The report body: exactly the fields the sheet previews, the prompt only when asked, nothing that identifies anyone. */
class ReplyReportsTest {
    private val target = ReportTarget(
        conversationId = "chat-7f3a",
        replyId = "msg-91c2",
        reply = "  Here is the offensive reply.  ",
        prompt = "my question",
        model = "claude-opus-5-5",
    )

    private fun body(report: ReplyReport): JsonObject = Json.parseToJsonElement(ReplyReports.json(report)).jsonObject

    @Test
    fun `the body has exactly the report fields, and no ids`() {
        val json = body(ReplyReports.build(target, ReportReason.HARASSMENT, "rude", includePrompt = true, appVersion = "0.3.0"))
        assertEquals(setOf("v", "reason", "note", "reply", "prompt", "model", "app_version"), json.keys)
        assertTrue(json.keys.all { it in ReplyReports.FIELDS })
        assertEquals("harassment", json.getValue("reason").jsonPrimitive.content)
        assertEquals("Here is the offensive reply.", json.getValue("reply").jsonPrimitive.content)
        assertEquals("my question", json.getValue("prompt").jsonPrimitive.content)
        assertEquals("rude", json.getValue("note").jsonPrimitive.content)
        assertEquals("claude-opus-5-5", json.getValue("model").jsonPrimitive.content)
        assertEquals("0.3.0", json.getValue("app_version").jsonPrimitive.content)
        assertEquals(1, json.getValue("v").jsonPrimitive.content.toInt())
        // The chat and message ids stay on the phone.
        val text = ReplyReports.json(ReplyReports.build(target, ReportReason.HARASSMENT, "rude", includePrompt = true, appVersion = "0.3.0"))
        assertFalse("chat-7f3a" in text)
        assertFalse("msg-91c2" in text)
    }

    @Test
    fun `the prompt is left out unless the toggle is on, and an empty note is left out`() {
        val report = ReplyReports.build(target, ReportReason.OTHER, "   ", includePrompt = false, appVersion = "0.3.0")
        assertNull(report.prompt)
        assertNull(report.note)
        val json = body(report)
        assertEquals(setOf("v", "reason", "reply", "model", "app_version"), json.keys)
        assertFalse("my question" in ReplyReports.json(report))
    }

    @Test
    fun `a reply with no message before it sends no prompt even with the toggle on`() {
        val report = ReplyReports.build(target.copy(prompt = null), ReportReason.OTHER, "", includePrompt = true, appVersion = "0.3.0")
        assertFalse("prompt" in body(report).keys)
    }

    @Test
    fun `long values are cut to the endpoint's limits`() {
        val long = target.copy(reply = "a".repeat(40_000), prompt = "b".repeat(9_000), model = "m".repeat(500))
        val report = ReplyReports.build(long, ReportReason.MISINFORMATION, "n".repeat(5_000), includePrompt = true, appVersion = "v".repeat(80))
        assertEquals(ReplyReports.MAX_REPLY, report.reply.length)
        assertEquals(ReplyReports.MAX_PROMPT, report.prompt!!.length)
        assertEquals(ReplyReports.MAX_NOTE, report.note!!.length)
        assertEquals(ReplyReports.MAX_MODEL, report.model.length)
        assertEquals(ReplyReports.MAX_VERSION, report.appVersion.length)
        assertTrue(ReplyReports.json(report).toByteArray().size < 64 * 1024)
    }

    @Test
    fun `every reason has its own wire name`() {
        assertEquals(
            listOf("offensive_or_hateful", "sexual", "violent_or_dangerous", "harassment", "misinformation", "other"),
            ReportReason.entries.map { it.wire },
        )
    }
}
