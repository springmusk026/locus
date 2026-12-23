package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.CloudSecrets
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import io.ktor.client.request.HttpRequestData
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #785: Claude Opus 5.6, Sonnet 5.6, Fable 5.2 and Mythos 5.2 on a Bedrock provider go to bedrock-runtime's Messages
 * API (`POST https://bedrock-runtime.{region}.amazonaws.com/anthropic/v1/messages`, AWS's Messages API page, read
 * 2026-12-23), with the stored bedrock-mantle address unchanged; every other request is what it was, byte for byte,
 * but for the `thinking` of #895.
 * Fake keys only.
 */
class BedrockRuntimeWireTest {
    @BeforeTest
    @AfterTest
    fun forget() {
        RejectedFields.clear()
        GoogleServiceAccount.clearCache()
    }

    private val request = ChatRequest("sys", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())
    private val runtimeModels = listOf(
        "global.anthropic.claude-opus-5-6", "global.anthropic.claude-sonnet-5-6", "global.anthropic.claude-fable-5-2", "us.anthropic.claude-mythos-5-2",
    )
    private val keys = AwsCredentials("AKIDFAKEFAKEFAKE", "fake-secret-access-key", "fake-session-token")
    private val storedKeys = CloudSecrets.awsKeys(keys.accessKeyId, keys.secretAccessKey, keys.sessionToken.orEmpty())

    private fun config(region: String, model: String) =
        ProviderConfig("b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock(region).baseUrl, model, effort = "high")

    /** Streams [request] for [model] in [region] with [secret], and returns what was sent and the reply's text. */
    private suspend fun send(region: String, model: String, secret: String, baseUrl: String? = null): Pair<ScriptedServer, String> {
        val server = ScriptedServer(listOf(200 to anthropicHi))
        val c = config(region, model).let { if (baseUrl != null) it.copy(baseUrl = baseUrl) else it }
        val turn = (AnthropicChatModel(server.client, c, secret).stream(request).toList().last() as ChatEvent.Completed).turn
        return server to turn.text
    }

    private fun HttpRequestData.headerMap(): Map<String, String> = headers.entries().associate { it.key to it.value.joinToString(",") }

    /** The SigV4 headers for [sent] as signed for [host] and [service] at the request's own `x-amz-date`. */
    private fun expectedSignature(sent: HttpRequestData, body: String, host: String, region: String, service: String): Map<String, String> {
        val at = Instant.from(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).parse(sent.headers["x-amz-date"]))
        return SigV4.sign("POST", "/anthropic/v1/messages", mapOf("host" to host), body.toByteArray(), keys, region, service, at)
    }

    @Test
    fun `the runtime-only models with a Bedrock API key go to bedrock-runtime with x-api-key`() = runTest {
        for (model in runtimeModels) {
            val (server, text) = send("us-east-1", model, "fake-bedrock-api-key")
            val sent = server.requests.single()
            assertEquals("https://bedrock-runtime.us-east-1.amazonaws.com/anthropic/v1/messages", sent.url.toString(), model)
            assertEquals(
                mapOf("x-api-key" to "fake-bedrock-api-key", "anthropic-version" to AnthropicChatModel.API_VERSION, "Accept" to "*/*"),
                sent.headerMap(),
                model,
            )
            val body = server.json(0)
            assertEquals(JsonPrimitive(model), body["model"])
            assertEquals(JsonPrimitive(true), body["stream"])
            assertEquals(JsonPrimitive("high"), body["output_config"]?.jsonObject?.get("effort"), model)
            assertNull(body["fallbacks"])
            assertNull(body["context_management"])
            // The hand-written SSE reply is read as on Anthropic's API.
            assertEquals("Hi", text, model)
        }
    }

    @Test
    fun `the runtime-only models with access keys are signed for service bedrock and the runtime host`() = runTest {
        for (model in runtimeModels) {
            val (server, text) = send("eu-central-1", model, storedKeys)
            val sent = server.requests.single()
            assertEquals("https://bedrock-runtime.eu-central-1.amazonaws.com/anthropic/v1/messages", sent.url.toString(), model)
            val auth = sent.headers["Authorization"].orEmpty()
            assertTrue(Regex("^AWS4-HMAC-SHA256 Credential=AKIDFAKEFAKEFAKE/\\d{8}/eu-central-1/bedrock/aws4_request, ").containsMatchIn(auth), auth)
            assertTrue("SignedHeaders=host;x-amz-date;x-amz-security-token," in auth, auth)
            val expected = expectedSignature(sent, server.body(0), "bedrock-runtime.eu-central-1.amazonaws.com", "eu-central-1", "bedrock")
            assertEquals(expected + ("anthropic-version" to AnthropicChatModel.API_VERSION) + ("Accept" to "*/*"), sent.headerMap(), model)
            assertNull(sent.headers["x-api-key"])
            assertEquals("Hi", text, model)
        }
    }

    @Test
    fun `mantle models have their exact request, with an API key`() = runTest {
        for (model in listOf("anthropic.claude-opus-5-5", "us.anthropic.claude-opus-5-5", "anthropic.claude-fable-5-1")) {
            val (server, _) = send("us-east-1", model, "fake-bedrock-api-key")
            val sent = server.requests.single()
            assertEquals("https://bedrock-mantle.us-east-1.api.aws/anthropic/v1/messages", sent.url.toString())
            assertEquals(mapOf("Authorization" to "Bearer fake-bedrock-api-key", "anthropic-version" to "2026-10-21", "Accept" to "*/*"), sent.headerMap())
            assertEquals(
                """{"model":"$model","max_tokens":64000,"stream":true,"system":[{"type":"text","text":"sys","cache_control":{"type":"ephemeral"}}],""" +
                    """"messages":[{"role":"user","content":[{"type":"text","text":"hi","cache_control":{"type":"ephemeral"}}]}],"thinking":{"type":"adaptive","display":"summarized"},"output_config":{"effort":"high"}}""",
                server.body(0),
            )
        }
    }

    @Test
    fun `mantle models keep their signature, for service bedrock-mantle and the mantle host`() = runTest {
        val (server, _) = send("eu-central-1", "anthropic.claude-opus-5-5", storedKeys)
        val sent = server.requests.single()
        assertEquals("https://bedrock-mantle.eu-central-1.api.aws/anthropic/v1/messages", sent.url.toString())
        val expected = expectedSignature(sent, server.body(0), "bedrock-mantle.eu-central-1.api.aws", "eu-central-1", "bedrock-mantle")
        assertEquals(expected + ("anthropic-version" to "2026-10-21") + ("Accept" to "*/*"), sent.headerMap())
        assertTrue("/eu-central-1/bedrock-mantle/aws4_request" in sent.headers["Authorization"].orEmpty())
    }

    @Test
    fun `Vertex, Anthropic's API and a gateway send what they did, also for the runtime-only models`() = runTest {
        val vertex = "https://aiplatform.googleapis.com/v1/projects/my-project/locations/global/publishers/anthropic/models"
        val (v, _) = send("us-east-1", "claude-opus-5-6", "fake-access-token", baseUrl = vertex)
        assertEquals("$vertex/claude-opus-5-6:streamRawPredict", v.requests.single().url.toString())
        assertEquals(mapOf("Authorization" to "Bearer fake-access-token", "Accept" to "*/*"), v.requests.single().headerMap())
        val (v55, _) = send("us-east-1", "claude-opus-5-5", "fake-access-token", baseUrl = vertex)
        assertEquals(
            """{"anthropic_version":"2026-10-21","max_tokens":64000,"stream":true,"system":[{"type":"text","text":"sys","cache_control":{"type":"ephemeral"}}],""" +
                """"messages":[{"role":"user","content":[{"type":"text","text":"hi","cache_control":{"type":"ephemeral"}}]}],"thinking":{"type":"adaptive","display":"summarized"},"output_config":{"effort":"high"}}""",
            v55.body(0),
        )

        val (a, _) = send("us-east-1", "claude-opus-5-5", "fake-key", baseUrl = "https://api.anthropic.com")
        assertEquals("https://api.anthropic.com/v1/messages", a.requests.single().url.toString())
        assertEquals(
            mapOf(
                "x-api-key" to "fake-key", "anthropic-version" to "2026-10-21",
                "anthropic-beta" to "server-side-fallback-2026-07-01,compact-2026-01-12", "Accept" to "*/*",
            ),
            a.requests.single().headerMap(),
        )
        assertEquals(
            """{"model":"claude-opus-5-5","max_tokens":64000,"stream":true,"system":[{"type":"text","text":"sys","cache_control":{"type":"ephemeral","ttl":"1h"}}],""" +
                """"messages":[{"role":"user","content":[{"type":"text","text":"hi","cache_control":{"type":"ephemeral"}}]}],"thinking":{"type":"adaptive","display":"summarized"},""" +
                """"output_config":{"effort":"high"},"fallbacks":"default","context_management":{"edits":[{"type":"compact_20260112"}]}}""",
            a.body(0),
        )

        for (model in listOf("claude-opus-5-5", "global.anthropic.claude-opus-5-6")) {
            val (g, _) = send("us-east-1", model, "fake-key", baseUrl = "https://gateway.example.com")
            assertEquals("https://gateway.example.com/v1/messages", g.requests.single().url.toString(), model)
            assertEquals("fake-key", g.requests.single().headers["x-api-key"])
            assertNull(g.requests.single().headers["Authorization"])
        }
        val (g, _) = send("us-east-1", "claude-opus-5-5", "fake-key", baseUrl = "https://gateway.example.com")
        assertEquals(
            """{"model":"claude-opus-5-5","max_tokens":64000,"stream":true,"system":[{"type":"text","text":"sys","cache_control":{"type":"ephemeral"}}],""" +
                """"messages":[{"role":"user","content":[{"type":"text","text":"hi","cache_control":{"type":"ephemeral"}}]}],"thinking":{"type":"adaptive","display":"summarized"},""" +
                """"output_config":{"effort":"high"},"context_management":{"edits":[{"type":"compact_20260112"}]}}""",
            g.body(0),
        )
    }

    @Test
    fun `Bedrock lists the runtime-only models without a request`() = runTest {
        val server = ScriptedServer(emptyList())
        val listed = ModelLister.list(server.client, config("us-east-1", ""), "fake-bedrock-api-key")
        listOf("global.anthropic.claude-opus-5-6", "global.anthropic.claude-sonnet-5-6", "global.anthropic.claude-fable-5-2").forEach { id ->
            assertEquals(1_000_000, listed.single { it.id == id }.contextWindow, id)
        }
        assertTrue(server.requests.isEmpty())
    }
}
