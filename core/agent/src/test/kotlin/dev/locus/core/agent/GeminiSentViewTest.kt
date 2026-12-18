package dev.locus.core.agent

import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.GeminiChatModel
import dev.locus.core.llm.wireBody
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.GEMINI_BASE_URL
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "What was sent" for a native Gemini request: its system instruction, contents and function declarations. */
class GeminiSentViewTest {
    private val config = ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-neon", effort = "high")
    private val model = GeminiChatModel(HttpClient(MockEngine { respond("") }), config, "fake-gemini-key")

    @Test
    fun `the view splits a Gemini body into system, tools and turns`() {
        val call = Part.ToolCall("fc-1", "list_files", """{"path":"."}""")
        val raw = """{"parts":[{"text":"Thinking","thought":true},{"functionCall":{"name":"list_files","args":{"path":"."},"id":"fc-1"},"thoughtSignature":"c2ln"}],"callIds":["fc-1"]}"""
        val request = ChatRequest(
            "You are Locus.",
            listOf(
                Message("u", "c", Role.USER, listOf(Part.Text("list")), 0),
                Message("a", "c", Role.ASSISTANT, listOf(call), 1, ApiFormat.GEMINI, raw),
                Message("t", "c", Role.TOOL, listOf(Part.ToolResult("fc-1", "list_files", "a.txt")), 2),
            ),
            listOf(ToolSpec("list_files", "List files", JsonObject(mapOf("type" to JsonPrimitive("object"))))),
        )
        val view = SentView.fromBody(ApiFormat.GEMINI, config.name, config.model, config.baseUrl, model.wireBody(request)!!, SecretScrubber())
        assertEquals("You are Locus.", view.system)
        assertEquals(listOf("list_files"), view.tools.map { it.name })
        assertEquals(listOf("user", "model", "user"), view.messages.map { it.role })
        assertEquals(listOf(SentBlock.Text("list")), view.messages[0].blocks)
        assertEquals("thought", (view.messages[1].blocks[0] as SentBlock.Other).type)
        assertEquals("fc-1", (view.messages[1].blocks[1] as SentBlock.ToolCall).id)
        assertEquals(SentBlock.ToolResult("fc-1", "a.txt", isError = false), view.messages[2].blocks.single())
        assertTrue(view.params.any { it.first == "generationConfig" })
        assertFalse(view.params.any { it.first == "contents" || it.first == "systemInstruction" })
        assertTrue(view.estimate.messages > 0)
    }

    @Test
    fun `inline data is shown as a labelled image, never its bytes`() {
        val b64 = java.util.Base64.getEncoder().encodeToString(ByteArray(300_000) { (it % 251).toByte() })
        val body = Json.parseToJsonElement("""{"contents":[{"role":"user","parts":[{"inlineData":{"mimeType":"image/png","data":"$b64"}}]}]}""") as JsonObject
        val out = SecretScrubber().scrub(body).toString()
        assertFalse(b64.take(64) in out)
        assertTrue("[image, " in out, out)
    }
}
