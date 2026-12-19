package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.CloudSecrets
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Claude on Amazon Bedrock (bedrock-mantle, https://platform.claude.com/docs/en/build-with-claude/claude-in-amazon-bedrock)
 * and Google Vertex AI (https://platform.claude.com/docs/en/build-with-claude/claude-models-on-google-cloud/google-managed)
 * through the Messages adapter: where requests go, how they're authorized, and what the body leaves out.
 */
class AnthropicCloudWireTest {
    @BeforeTest
    @AfterTest
    fun forget() {
        RejectedFields.clear()
        GoogleServiceAccount.clearCache()
    }

    private val bedrock = ProviderConfig("b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, "https://bedrock-mantle.eu-central-1.api.aws/anthropic", "anthropic.claude-opus-5-5", effort = "high")
    private val vertex = ProviderConfig("v", "Vertex", ApiFormat.ANTHROPIC_MESSAGES, "https://aiplatform.googleapis.com/v1/projects/my-project/locations/global/publishers/anthropic/models", "claude-opus-5-5", effort = "high")
    private val request = ChatRequest("sys", listOf(Message("m", "c", Role.USER, listOf(Part.Text("hi")), 0)), ConnectionTest.request.tools)
    private val done = sse(
        "message_start" to """{"type":"message_start","message":{"id":"m","role":"assistant","content":[],"usage":{"input_tokens":5,"output_tokens":1}}}""",
        "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}""",
        "message_stop" to """{"type":"message_stop"}""",
    )

    @Test
    fun `Bedrock with an API key posts to bedrock-mantle with a Bearer token and no x-api-key`() = runTest {
        val engine = RecordingEngine(body = done)
        AnthropicChatModel(engine.client, bedrock, "fake-bedrock-key").stream(request).toList()
        val sent = engine.requests.single()
        assertEquals("https://bedrock-mantle.eu-central-1.api.aws/anthropic/v1/messages", sent.url.toString())
        assertEquals("Bearer fake-bedrock-key", sent.headers[HttpHeaders.Authorization])
        assertNull(sent.headers["x-api-key"])
        assertEquals(AnthropicChatModel.API_VERSION, sent.headers["anthropic-version"])
        val body = LlmJson.parseToJsonElement(engine.lastBody()).jsonObject
        assertEquals(JsonPrimitive("anthropic.claude-opus-5-5"), body["model"])
        // The capability tables know the model through its Claude API id: effort goes out.
        assertEquals(JsonPrimitive("high"), body["output_config"]?.jsonObject?.get("effort"))
        // No beta features the Bedrock page doesn't list, and no server-side fallback.
        assertNull(sent.headers["anthropic-beta"])
        assertNull(body["context_management"])
        assertNull(body["fallbacks"])
    }

    @Test
    fun `Bedrock with access keys signs the request with SigV4 for bedrock-mantle`() = runTest {
        val engine = RecordingEngine(body = done)
        val keys = CloudSecrets.awsKeys("AKIDFAKEFAKEFAKE", "fake-secret-access-key", "fake-session-token")
        AnthropicChatModel(engine.client, bedrock, keys).stream(request).toList()
        val sent = engine.requests.single()
        val auth = sent.headers[HttpHeaders.Authorization].orEmpty()
        assertTrue(auth.startsWith("AWS4-HMAC-SHA256 Credential=AKIDFAKEFAKEFAKE/"), auth)
        assertTrue("/eu-central-1/bedrock-mantle/aws4_request" in auth, auth)
        assertTrue("SignedHeaders=host;x-amz-date;x-amz-security-token" in auth, auth)
        assertEquals("fake-session-token", sent.headers["x-amz-security-token"])
        assertTrue(sent.headers["x-amz-date"].orEmpty().matches(Regex("\\d{8}T\\d{6}Z")))
        assertNull(sent.headers["x-api-key"])
        assertFalse(engine.lastBody().contains("fake-secret-access-key"))
    }

    @Test
    fun `Vertex puts the model in the URL and the version in the body, with a Bearer token`() = runTest {
        val engine = RecordingEngine(body = done)
        AnthropicChatModel(engine.client, vertex, "fake-access-token").stream(request).toList()
        val sent = engine.requests.single()
        assertEquals(
            "https://aiplatform.googleapis.com/v1/projects/my-project/locations/global/publishers/anthropic/models/claude-opus-5-5:streamRawPredict",
            sent.url.toString(),
        )
        assertEquals("Bearer fake-access-token", sent.headers[HttpHeaders.Authorization])
        assertNull(sent.headers["x-api-key"])
        assertNull(sent.headers["anthropic-version"])
        assertNull(sent.headers["anthropic-beta"])
        val body = LlmJson.parseToJsonElement(engine.lastBody()).jsonObject
        assertNull(body["model"])
        assertEquals(JsonPrimitive(AnthropicChatModel.API_VERSION), body["anthropic_version"])
        assertNull(body["context_management"])
    }

    @Test
    fun `Vertex multi-region and regional hosts, and dated model ids`() = runTest {
        val cases = listOf(
            "us" to "https://aiplatform.us.rep.googleapis.com/v1/projects/my-project/locations/us/publishers/anthropic/models/claude-haiku-4-5@20251001:streamRawPredict",
            "us-east5" to "https://us-east5-aiplatform.googleapis.com/v1/projects/my-project/locations/us-east5/publishers/anthropic/models/claude-haiku-4-5@20251001:streamRawPredict",
        )
        cases.forEach { (location, url) ->
            val engine = RecordingEngine(body = done)
            val config = vertex.copy(baseUrl = dev.locus.core.model.AnthropicCloud.Vertex("my-project", location).baseUrl, model = "claude-haiku-4-5@20251001")
            AnthropicChatModel(engine.client, config, "fake-access-token").stream(request).toList()
            assertEquals(url, engine.requests.single().url.toString())
        }
    }

    @Test
    fun `cloud hosts don't compact on the server, Anthropic's API still does`() {
        assertTrue(AnthropicChatModel.compactsOnServer("claude-opus-5-5", AnthropicChatModel.DEFAULT_BASE_URL))
        assertFalse(AnthropicChatModel.compactsOnServer("claude-opus-5-5", vertex.baseUrl))
        assertFalse(AnthropicChatModel.compactsOnServer("anthropic.claude-opus-5-5", bedrock.baseUrl))
    }

    @Test
    fun `the model list is the documented ids, without a request`() = runTest {
        val engine = RecordingEngine(body = "")
        val listed = ModelLister.list(engine.client, bedrock, "fake-bedrock-key").map { it.id }
        assertTrue("anthropic.claude-opus-5-5" in listed)
        assertTrue("claude-haiku-4-5@20251001" in ModelLister.list(engine.client, vertex, "fake").map { it.id })
        assertTrue(engine.requests.isEmpty())
    }

    @Test
    fun `incomplete stored access keys fail with a clear message`() = runTest {
        val engine = RecordingEngine(body = done)
        val e = runCatching { AnthropicChatModel(engine.client, bedrock, """{"accessKeyId":"AKIDFAKE"}""").stream(request).toList() }.exceptionOrNull()
        assertTrue(e is LlmException && "access keys" in e.message.orEmpty(), e.toString())
        assertTrue(engine.requests.isEmpty())
    }
}
