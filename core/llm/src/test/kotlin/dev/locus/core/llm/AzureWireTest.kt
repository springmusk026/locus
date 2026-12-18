package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Azure OpenAI's v1 API on the wire (https://learn.microsoft.com/en-us/azure/ai-foundry/openai/api-version-lifecycle):
 * the same OpenAI paths under `/openai/v1`, the key in `api-key` and no Authorization, the deployment as `model`,
 * no api-version. Every other host keeps `Authorization: Bearer`.
 */
class AzureWireTest {
    @BeforeTest
    @AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private val azure = ProviderConfig("az", "Azure OpenAI", ApiFormat.OPENAI_CHAT, "https://res.openai.azure.com/openai/v1", "my-deployment")
    private val openAi = azure.copy(id = "oa", name = "OpenAI", baseUrl = "https://api.openai.com/v1")
    private val request = ChatRequest("sys", listOf(Message("m", "c", Role.USER, listOf(Part.Text("hi")), 0)), ConnectionTest.request.tools)
    private val done = sse(null to """{"choices":[{"delta":{"content":"Hi"},"finish_reason":"stop"}]}""", null to "[DONE]")

    @Test
    fun `Azure chat requests carry api-key and the deployment, with the body OpenAI gets`() = runTest {
        val onAzure = RecordingEngine(body = done)
        OpenAiChatModel(onAzure.client, azure, "fake-key").stream(request).toList()
        val sent = onAzure.requests.single()
        assertEquals("https://res.openai.azure.com/openai/v1/chat/completions", sent.url.toString())
        assertEquals("fake-key", sent.headers["api-key"])
        assertNull(sent.headers[HttpHeaders.Authorization])
        assertNull(sent.url.parameters["api-version"])
        val body = LlmJson.parseToJsonElement(onAzure.lastBody()).jsonObject
        assertEquals(JsonPrimitive("my-deployment"), body["model"])

        val onOpenAi = RecordingEngine(body = done)
        OpenAiChatModel(onOpenAi.client, openAi, "fake-key").stream(request).toList()
        val plain = onOpenAi.requests.single()
        assertEquals("Bearer fake-key", plain.headers[HttpHeaders.Authorization])
        assertNull(plain.headers["api-key"])
        // The same body on both: streaming with usage, the tools, the deployment as the model.
        assertEquals(LlmJson.parseToJsonElement(onOpenAi.lastBody()), body)
    }

    @Test
    fun `the other Azure hosts take api-key too, and http or lookalike hosts get Bearer`() = runTest {
        listOf("https://res.services.ai.azure.com/openai/v1", "https://res.cognitiveservices.azure.com/openai/v1").forEach { url ->
            val engine = RecordingEngine(body = done)
            OpenAiChatModel(engine.client, azure.copy(baseUrl = url), "fake-key").stream(request).toList()
            assertEquals("fake-key", engine.requests.single().headers["api-key"], url)
            assertNull(engine.requests.single().headers[HttpHeaders.Authorization], url)
        }
        listOf("http://res.openai.azure.com/openai/v1", "https://res.openai.azure.com.example.net/openai/v1").forEach { url ->
            val engine = RecordingEngine(body = done)
            OpenAiChatModel(engine.client, azure.copy(baseUrl = url), "fake-key").stream(request).toList()
            assertEquals("Bearer fake-key", engine.requests.single().headers[HttpHeaders.Authorization], url)
            assertNull(engine.requests.single().headers["api-key"], url)
        }
    }

    @Test
    fun `Responses on an Azure address uses api-key, and the ChatGPT sign-in stays Bearer`() = runTest {
        val completed = sse(null to """{"type":"response.completed","response":{"id":"r","status":"completed","output":[]}}""")
        val config = azure.copy(format = ApiFormat.OPENAI_RESPONSES)
        val onAzure = RecordingEngine(body = completed)
        OpenAiResponsesModel(onAzure.client, config, apiKey = "fake-key").stream(request).toList()
        val sent = onAzure.requests.single()
        assertEquals("https://res.openai.azure.com/openai/v1/responses", sent.url.toString())
        assertEquals("fake-key", sent.headers["api-key"])
        assertNull(sent.headers[HttpHeaders.Authorization])

        val onOpenAi = RecordingEngine(body = completed)
        OpenAiResponsesModel(onOpenAi.client, openAi.copy(format = ApiFormat.OPENAI_RESPONSES), apiKey = "fake-key").stream(request).toList()
        assertEquals("Bearer fake-key", onOpenAi.requests.single().headers[HttpHeaders.Authorization])

        val signedIn = RecordingEngine(body = completed)
        val plan = openAi.copy(format = ApiFormat.CHATGPT, baseUrl = "https://chatgpt.com/backend-api/codex")
        OpenAiResponsesModel(signedIn.client, plan, apiKey = null, bearer = BearerSource { "at-1" }).stream(request).toList()
        assertEquals("Bearer at-1", signedIn.requests.single().headers[HttpHeaders.Authorization])
        assertNull(signedIn.requests.single().headers["api-key"])
    }

    @Test
    fun `the model list on Azure asks the v1 models endpoint with api-key`() = runTest {
        val seen = mutableListOf<HttpRequestData>()
        val client = HttpClient(MockEngine { seen += it; respond("""{"data":[{"id":"gpt-5-mini"}],"object":"list"}""", headers = headersOf(HttpHeaders.ContentType, "application/json")) })
        assertEquals(listOf("gpt-5-mini"), ModelLister.list(client, azure, "fake-key").map { it.id })
        assertEquals("https://res.openai.azure.com/openai/v1/models", seen.single().url.toString())
        assertEquals("fake-key", seen.single().headers["api-key"])
        assertNull(seen.single().headers[HttpHeaders.Authorization])

        ModelLister.list(client, openAi, "fake-key")
        assertEquals("Bearer fake-key", seen.last().headers[HttpHeaders.Authorization])
        assertNull(seen.last().headers["api-key"])
    }

    @Test
    fun `an api-key header in failure text is scrubbed`() {
        assertEquals("api-key: [secret]", FailureText.scrub("api-key: fake-azure-key-0123456789"))
        assertEquals("""{"api-key":"[secret]"}""", FailureText.scrub("""{"api-key":"fake-azure-key-0123456789"}"""))
    }
}
