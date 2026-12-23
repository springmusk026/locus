package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.FoundTool
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What #782 and #783 add never changes a request that doesn't need it: an ordinary Anthropic request is the bytes it
 * always was, and the other adapters send the same with the new records in the history as without.
 */
class HistoryRecordsIdentityTest {
    private val http = RecordingEngine(body = "").client
    private fun json(text: String): JsonObject = LlmJson.parseToJsonElement(text).jsonObject

    private val tools = listOf(
        ToolSpec("read_file", "Reads a file", json("""{"type":"object","properties":{"path":{"type":"string"},"limit":{"type":"integer"}},"required":["path","limit"]}"""), strict = true),
        ToolSpec("find_tools", "Finds tools", json("""{"type":"object"}"""), strict = true),
        ToolSpec("call_tool", "Calls a tool", json("""{"type":"object"}"""), strict = true),
    )
    private val deferred = listOf(
        ToolSpec("mcp__linear__create_issue", "Linear: Creates an issue", json("""{"type":"object","properties":{"title":{"type":"string"}},"required":["title"]}"""), strict = true),
    )
    private val history = listOf(
        Message("u1", "c", Role.USER, listOf(Part.Text("read a")), 0),
        Message(
            "a1", "c", Role.ASSISTANT, listOf(Part.Text("Reading."), Part.ToolCall("toolu_1", "read_file", """{"path":"a","limit":5}""")), 1,
            format = ApiFormat.ANTHROPIC_MESSAGES,
            rawPayload = """[{"type":"thinking","thinking":"plan","signature":"sig-1"},{"type":"text","text":"Reading."},""" +
                """{"type":"tool_use","id":"toolu_1","name":"read_file","input":{"path":"a","limit":5}}]""",
        ),
        Message("t1", "c", Role.TOOL, listOf(Part.ToolResult("toolu_1", "read_file", "contents")), 2),
        Message("u2", "c", Role.USER, listOf(Part.Text("thanks")), 3),
    )

    private val expectedAnthropic = EXPECTED_ANTHROPIC

    @Test
    fun `an ordinary Anthropic request is the bytes it always was`() {
        val model = AnthropicChatModel(http, ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"), "k")
        val body = model.buildBody(ChatRequest("sys", history, tools, "key", deferredTools = deferred))
        assertEquals(expectedAnthropic, LlmJson.encodeToString(JsonObject.serializer(), body))
    }

    /** [history] with the new records on its assistant turns. */
    private fun withRecords(messages: List<Message>) = messages.map { m ->
        if (m.role != Role.ASSISTANT) m else m.copy(
            parts = m.parts + Part.FoundTools(listOf(FoundTool("mcp__linear__create_issue", "old", json("""{"type":"object"}"""), strict = true))) +
                Part.ThinkingDropped("gpt-5.5") + Part.ThinkingDropped("gemini-3.6-flash", byHand = true),
        )
    }

    @Test
    fun `OpenAI Chat, Responses and Gemini ignore the new records`() {
        val other = listOf(
            Message("u3", "c", Role.USER, listOf(Part.Text("more")), 4),
            Message("a2", "c", Role.ASSISTANT, listOf(Part.Text("Sure.")), 5),
            Message("u4", "c", Role.USER, listOf(Part.Text("go")), 6),
        )
        val messages = history + other
        val chat = OpenAiChatModel(http, ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "gpt-5.5"), "k")
        val responses = OpenAiResponsesModel(http, ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.5"), "k")
        val gemini = GeminiChatModel(http, ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-3.6-flash"), "k")
        val bodies = listOf<(ChatRequest) -> JsonObject>({ chat.buildBody(it) }, { responses.buildBody(it) }, { gemini.buildBody(it) })
        bodies.forEachIndexed { i, build ->
            val plain = build(ChatRequest("sys", messages, tools, "key", deferredTools = deferred))
            val recorded = build(ChatRequest("sys", withRecords(messages), tools, "key", deferredTools = deferred))
            assertEquals(plain.toString(), recorded.toString(), "adapter $i")
        }
    }

    private companion object {
        /** The request as Locus sent it before #782 and #783, written out. */
        const val EXPECTED_ANTHROPIC =
            """{"model":"claude-opus-5-5","max_tokens":64000,"stream":true,"system":[{"type":"text","text":"sys","cache_control":{"type":"ephemeral"""" +
            ""","ttl":"1h"}}],"messages":[{"role":"user","content":[{"type":"text","text":"read a"}]},{"role":"assistant","content":[{"type":"thinking"""" +
            ""","thinking":"plan","signature":"sig-1"},{"type":"text","text":"Reading."},{"type":"tool_use","id":"toolu_1","name":"read_file"""" +
            ""","input":{"path":"a","limit":5}}]},{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1"""" +
            ""","content":"contents"},{"type":"text","text":"thanks","cache_control":{"type":"ephemeral"}}]}]""" +
            ""","tools":[{"type":"tool_search_tool_bm25_20251119","name":"tool_search_tool_bm25"},{"name":"read_file","description":"Reads a file"""" +
            ""","input_schema":{"type":"object","properties":{"path":{"type":"string"},"limit":{"type":"integer"}},"required":["path","limit"]""" +
            ""","additionalProperties":false},"strict":true,"eager_input_streaming":true},{"name":"call_tool","description":"Calls a tool"""" +
            ""","input_schema":{"type":"object"},"eager_input_streaming":true,"defer_loading":true},{"name":"find_tools","description":"Finds tools"""" +
            ""","input_schema":{"type":"object"},"eager_input_streaming":true,"defer_loading":true},{"name":"mcp__linear__create_issue"""" +
            ""","description":"Linear: Creates an issue","input_schema":{"type":"object","properties":{"title":{"type":"string"}},"required":["title"]""" +
            ""","additionalProperties":false},"strict":true,"eager_input_streaming":true,"defer_loading":true}],"thinking":{"type":"adaptive"""" +
            ""","display":"summarized"},"fallbacks":"default","context_management":{"edits":[{"type":"compact_20260112"}]}}"""
    }
}
