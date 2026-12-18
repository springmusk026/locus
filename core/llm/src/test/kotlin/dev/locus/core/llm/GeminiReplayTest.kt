package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Thought signatures replayed exactly as received, and turns from other formats rebuilt so Gemini 3 takes them
 * (https://aistudio.google.com/docs/thought-signatures.md?generate-content=true).
 */
class GeminiReplayTest {
    private val config = ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-3.6-flash")
    private val gemini = GeminiChatModel(RecordingEngine(body = "").client, config, "fake-gemini-key")
    private fun msg(id: String, role: Role, parts: List<Part>, format: ApiFormat? = null, raw: String? = null) = Message(id, "c", role, parts, 0, format, raw)

    private fun contents(messages: List<Message>): JsonArray = gemini.buildBody(ChatRequest("", messages, emptyList()))["contents"]!!.jsonArray

    @Test
    fun `a stored Gemini turn goes back byte for byte, signatures, thoughts and order included`() = runTest {
        // The thought part's key order and the empty part with only a signature are kept as received.
        val parts = """[{"text":"Thinking about it","thought":true,"thoughtSignature":"c2lnLTE="},{"text":"Done."},{"text":"","thoughtSignature":"c2lnLTI="}]"""
        val raw = """{"parts":$parts,"callIds":[]}"""
        val history = listOf(
            msg("u", Role.USER, listOf(Part.Text("hi"))),
            msg("a", Role.ASSISTANT, listOf(Part.Text("Done.")), ApiFormat.GEMINI, raw),
            msg("u2", Role.USER, listOf(Part.Text("thanks"))),
        )
        assertEquals(parts, contents(history)[1].jsonObject["parts"].toString())
    }

    @Test
    fun `a streamed turn's raw parts replay exactly`() = runTest {
        val stream = sse(
            null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"Let me check.","thoughtSignature":"QUJD"}]}}]}""",
            null to """{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"list_files","args":{"path":"."},"id":"x1"},"thoughtSignature":"REVG"}]},"finishReason":"STOP"}]}""",
        )
        val model = GeminiChatModel(RecordingEngine(body = stream).client, config, "fake-gemini-key")
        val turn = (model.stream(ChatRequest("", listOf(msg("u", Role.USER, listOf(Part.Text("hi")))), emptyList())).toList().last() as ChatEvent.Completed).turn
        val history = listOf(
            msg("u", Role.USER, listOf(Part.Text("hi"))),
            msg("a", Role.ASSISTANT, listOf(Part.Text(turn.text)) + turn.toolCalls, ApiFormat.GEMINI, turn.rawPayload),
            msg("t", Role.TOOL, listOf(Part.ToolResult("x1", "list_files", "a.txt"))),
        )
        assertEquals(
            """[{"text":"Let me check.","thoughtSignature":"QUJD"},{"functionCall":{"name":"list_files","args":{"path":"."},"id":"x1"},"thoughtSignature":"REVG"}]""",
            contents(history)[1].jsonObject["parts"].toString(),
        )
    }

    @Test
    fun `a stored turn whose first call has no signature gets the dummy one there only`() {
        // Gemini 2.5 puts its signature on the first part of any type, here the text, so its first call has none.
        val parts = """[{"text":"Let me look.","thoughtSignature":"MjUtc2ln"},{"functionCall":{"name":"read_file","args":{"path":"a"},"id":"c1"}},""" +
            """{"functionCall":{"name":"read_file","args":{"path":"b"},"id":"c2"}}]"""
        val calls = listOf(Part.ToolCall("c1", "read_file", """{"path":"a"}"""), Part.ToolCall("c2", "read_file", """{"path":"b"}"""))
        val history = listOf(
            msg("u", Role.USER, listOf(Part.Text("read"))),
            msg("a", Role.ASSISTANT, listOf(Part.Text("Let me look.")) + calls, ApiFormat.GEMINI, """{"parts":$parts,"callIds":["c1","c2"]}"""),
        )
        assertEquals(
            """[{"text":"Let me look.","thoughtSignature":"MjUtc2ln"},""" +
                """{"functionCall":{"name":"read_file","args":{"path":"a"},"id":"c1"},"thoughtSignature":"skip_thought_signature_validator"},""" +
                """{"functionCall":{"name":"read_file","args":{"path":"b"},"id":"c2"}}]""",
            contents(history)[1].jsonObject["parts"].toString(),
        )
    }

    @Test
    fun `a turn from another provider is rebuilt with the dummy signature on its first call`() {
        val calls = listOf(Part.ToolCall("toolu_1", "read_file", """{"path":"a"}"""), Part.ToolCall("toolu_2", "read_file", """{"path":"b"}"""))
        val history = listOf(
            msg("u", Role.USER, listOf(Part.Text("read both"))),
            msg("a", Role.ASSISTANT, listOf(Part.Text("Reading.")) + calls, ApiFormat.ANTHROPIC_MESSAGES, """[{"type":"thinking","signature":"anthropic-only"}]"""),
            msg("t", Role.TOOL, listOf(Part.ToolResult("toolu_1", "read_file", "A"), Part.ToolResult("toolu_2", "read_file", "B"))),
        )
        val wire = contents(history)
        assertEquals(
            """[{"text":"Reading."},{"functionCall":{"name":"read_file","args":{"path":"a"},"id":"toolu_1"},"thoughtSignature":"skip_thought_signature_validator"},""" +
                """{"functionCall":{"name":"read_file","args":{"path":"b"},"id":"toolu_2"}}]""",
            wire[1].jsonObject["parts"].toString(),
        )
        assertTrue("anthropic-only" !in wire.toString(), "another format's raw payload never goes to Gemini")
        assertEquals(listOf("toolu_1", "toolu_2"), wire[2].jsonObject["parts"]!!.jsonArray.map { it.jsonObject["functionResponse"]!!.jsonObject["id"]!!.jsonPrimitive.content })
    }

    @Test
    fun `a turn from Gemini's OpenAI-compatible endpoint keeps the signature it got there`() {
        val call = Part.ToolCall("call_9", "list_files", "{}")
        val raw = """{"${OpenAiChatModel.EXTRAS_KEY}":{"call_9":{"google":{"thought_signature":"Q09NUEFU"}}}}"""
        val history = listOf(
            msg("u", Role.USER, listOf(Part.Text("go"))),
            msg("a", Role.ASSISTANT, listOf(call), ApiFormat.OPENAI_CHAT, raw),
        )
        assertEquals("Q09NUEFU", contents(history)[1].jsonObject["parts"]!!.jsonArray.single().jsonObject["thoughtSignature"]!!.jsonPrimitive.content)
    }

    @Test
    fun `images go inline, tool images after the results, and typed words join the same user turn`() {
        val dir = Files.createTempDirectory("gemini").toFile()
        val png = File(dir, "a.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val image = Part.Attachment("a.png", "image/png", png.path, "a.png", 3, 10, 20)
        val call = Part.ToolCall("v1", "view_image", "{}")
        val history = listOf(
            msg("u", Role.USER, listOf(image, Part.Text("look"))),
            msg("a", Role.ASSISTANT, listOf(call), ApiFormat.GEMINI, """{"parts":[{"functionCall":{"name":"view_image","args":{},"id":"v1"},"thoughtSignature":"Uw=="}],"callIds":["v1"]}"""),
            msg("t", Role.TOOL, listOf(Part.ToolResult("v1", "view_image", "Shown.", images = listOf(image)))),
            msg("u2", Role.USER, listOf(Part.Text("and now?"))),
        )
        val wire = contents(history)
        assertEquals(3, wire.size)
        assertEquals("""[{"inlineData":{"mimeType":"image/png","data":"AQID"}},{"text":"look"}]""", wire[0].jsonObject["parts"].toString())
        val tool = wire[2].jsonObject["parts"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("functionResponse", "text", "inlineData", "text"), tool.map { it.keys.single() })
        assertEquals("and now?", tool.last()["text"]!!.jsonPrimitive.content)
    }
}
