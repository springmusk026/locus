package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Longest reply (#901): what each API is sent, and nothing new while it's empty. */
class LongestReplyTest {
    @BeforeTest
    @AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private val request = ChatRequest("", listOf(Message("u1", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())
    private val claude = ProviderConfig("p", "P", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5")
    private val openAi = ProviderConfig("p", "P", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6")
    private val gemini = ProviderConfig("p", "P", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash-lite", effort = "high")
    private val chat = ProviderConfig("p", "P", ApiFormat.OPENAI_CHAT, "https://api.groq.com/openai/v1", "m")

    private fun body(config: ProviderConfig, request: ChatRequest = this.request): JsonObject =
        ChatModels.create(RecordingEngine(body = "").client, config, "k").wireBody(request)!!

    private fun JsonObject.generation(key: String) = getValue("generationConfig").jsonObject[key].toString()

    @Test
    fun `empty sends what was sent before`() {
        assertEquals("64000", body(claude)["max_tokens"].toString())
        assertEquals("64000", body(openAi)["max_output_tokens"].toString())
        assertEquals("64000", body(gemini).generation("maxOutputTokens"))
        assertNull(body(chat)["max_tokens"])
        assertNull(body(chat)["max_completion_tokens"])
    }

    @Test
    fun `a set limit goes to every API, higher than the default too`() {
        for (tokens in listOf(8_000, 100_000)) {
            assertEquals("$tokens", body(claude.copy(longestReply = tokens))["max_tokens"].toString())
            assertEquals("$tokens", body(openAi.copy(longestReply = tokens))["max_output_tokens"].toString())
            assertEquals("$tokens", body(gemini.copy(longestReply = tokens)).generation("maxOutputTokens"))
            assertEquals("$tokens", body(chat.copy(longestReply = tokens))["max_tokens"].toString())
            val direct = body(chat.copy(baseUrl = "https://api.openai.com/v1", longestReply = tokens))
            assertEquals("$tokens", direct["max_completion_tokens"].toString())
            assertNull(direct["max_tokens"])
        }
    }

    @Test
    fun `a side job keeps its smaller limit, and Chat Completions still isn't sent one`() {
        assertEquals("60", body(claude.copy(maxOutputTokens = 60, longestReply = 8_000))["max_tokens"].toString())
        assertEquals("1500", body(claude.copy(maxOutputTokens = 2_000, longestReply = 1_500))["max_tokens"].toString())
        // A title's 60 tokens would go to thinking there; the user's own limit still holds.
        assertEquals("8000", body(chat.copy(maxOutputTokens = 60, longestReply = 8_000))["max_tokens"].toString())
        assertEquals(1_024, ConnectionTest.configFor(claude.copy(longestReply = 8_000)).outputLimit)
        val test = body(ConnectionTest.configFor(chat.copy(baseUrl = "https://api.openai.com/v1", longestReply = 8_000)), ConnectionTest.request)
        assertEquals("1024", test["max_completion_tokens"].toString())
    }

    @Test
    fun `a Gemini thinking budget leaves half of it for the answer`() {
        fun budget(reply: Int?) = body(gemini.copy(longestReply = reply)).getValue("generationConfig").jsonObject.getValue("thinkingConfig").jsonObject["thinkingBudget"].toString()
        assertEquals("24576", budget(null))
        assertEquals("4000", budget(8_000))
        assertEquals("24576", budget(60_000))
    }

    @Test
    fun `a limit the user set isn't dropped when Gemini refuses it`() = runTest {
        val refusal = """{"error":{"code":400,"message":"maxOutputTokens: Unsupported value","status":"INVALID_ARGUMENT"}}"""
        suspend fun attempts(config: ProviderConfig): Int {
            val engine = RecordingEngine(HttpStatusCode.BadRequest, refusal)
            assertFailsWith<LlmException> { ChatModels.create(engine.client, config, "k").stream(request).toList() }
            return engine.requests.size
        }
        assertEquals(2, attempts(gemini))
        assertEquals(1, attempts(gemini.copy(longestReply = 100_000)))
        assertEquals("100000", body(gemini.copy(longestReply = 100_000)).generation("maxOutputTokens"))
    }
}
