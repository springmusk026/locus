package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Claude and Gemini model tables as the providers' pages had them on 2026-12-22 (#781). */
class ModelTables781Test {
    private val anthropic = "https://api.anthropic.com"
    private val done = sse(
        "message_start" to """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[]}}""",
        "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
    )

    /** The beta header and body Claude [model] gets on Anthropic's API, with a task budget asked for. */
    private suspend fun send(model: String): Pair<String, kotlinx.serialization.json.JsonObject> {
        val engine = RecordingEngine(body = done)
        val config = ProviderConfig("p", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, anthropic, model, effort = "high")
        val messages = listOf(Message("m1", "c", Role.USER, listOf(Part.Text("hi")), 0))
        AnthropicChatModel(engine.client, config, "key").stream(ChatRequest("s", messages, emptyList(), taskBudget = 200_000)).toList()
        return engine.requests.last().headers["anthropic-beta"].orEmpty() to LlmJson.parseToJsonElement(engine.lastBody()).jsonObject
    }

    @Test
    fun `Opus 5_6, Sonnet 5_6, Fable 5_2 and Mythos 5_2 get the features their pages list`() = runTest {
        for (model in listOf("claude-opus-5-6", "claude-sonnet-5-6", "claude-fable-5-2", "claude-mythos-5-2")) {
            val (_, body) = send(model)
            assertEquals("summarized", body["thinking"]?.jsonObject?.get("display")?.jsonPrimitive?.content, "$model shows its thinking")
        }
        for (model in listOf("claude-opus-5-6", "claude-sonnet-5-6", "claude-fable-5-2")) {
            val (betas, body) = send(model)
            assertTrue("server-side-fallback-2026-07-01" in betas, "$model fallback: $betas")
            assertEquals("default", body["fallbacks"]?.jsonPrimitive?.content, model)
        }
        // Mythos 5.2 isn't on the server-side fallback page.
        assertNull(send("claude-mythos-5-2").second["fallbacks"])
    }

    @Test
    fun `task budgets go to Opus 5_6 and Fable 5_2 but not Sonnet 5_6`() = runTest {
        for (model in listOf("claude-opus-5-6", "claude-fable-5-2")) {
            val (betas, body) = send(model)
            assertTrue("task-budgets-2026-03-13" in betas, model)
            assertEquals(200_000L, body["output_config"]!!.jsonObject["task_budget"]!!.jsonObject["total"]!!.jsonPrimitive.content.toLong())
        }
        val (betas, body) = send("claude-sonnet-5-6")
        assertFalse("task-budgets-2026-03-13" in betas)
        assertNull(body["output_config"]?.jsonObject?.get("task_budget"))
    }

    @Test
    fun `the lists match exact ids, not prefixes`() = runTest {
        val (betas, body) = send("claude-opus-5-6-preview")
        assertNull(body["thinking"])
        assertFalse("task-budgets-2026-03-13" in betas)
        assertNull(body["fallbacks"])
        assertFalse(MidChatEffort.documented(ApiFormat.ANTHROPIC_MESSAGES, anthropic, "claude-opus-5-6-preview"))
        assertFalse(AnthropicCapabilities.compaction("claude-haiku-4-5-20251001x"))
    }

    @Test
    fun `per-message effort and server compaction know the new models`() {
        assertTrue(MidChatEffort.documented(ApiFormat.ANTHROPIC_MESSAGES, anthropic, "claude-opus-5-6"))
        assertTrue(MidChatEffort.documented(ApiFormat.ANTHROPIC_MESSAGES, anthropic, "claude-sonnet-5-6"))
        AnthropicCapabilities.clear()
        for (model in listOf("claude-opus-5-6", "claude-sonnet-5-6", "claude-fable-5-2", "claude-mythos-5-2", "claude-haiku-4-5-20251001")) {
            assertTrue(AnthropicCapabilities.compaction(model), model)
        }
    }

    @Test
    fun `Gemini Helium takes every thinking level and is known to call tools, see and reason`() {
        assertEquals("minimal", GeminiThinking.level("gemini-helium", "none"))
        assertEquals("low", GeminiThinking.level("gemini-helium", "low"))
        assertEquals("medium", GeminiThinking.level("models/gemini-helium", "medium"))
        assertEquals("xhigh", GeminiThinking.level("gemini-helium", "max"))
        val caps = CapabilityRules.of(ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-helium")
        assertEquals(Support.YES, caps.tools)
        assertEquals(Support.YES, caps.vision)
        assertEquals(Support.YES, caps.reasoning)
        assertEquals(Support.YES, CapabilityRules.of(ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-helium-preview").tools)
        // Not every name that starts the same way.
        assertEquals(Support.UNKNOWN, CapabilityRules.of(ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-heliumx").tools)
    }
}
