package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud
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
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #785: what Amazon Bedrock and Vertex AI refuse a Claude model for, worded as what to do: a bare Bedrock id that needs
 * an inference profile, Bedrock's data retention mode, and Vertex's data sharing. Not retryable, not a key problem, the
 * body kept for Diagnostics; look-alike errors stay what they were.
 */
class CloudRefusalsTest {
    @BeforeTest
    @AfterTest
    fun forget() {
        RejectedFields.clear()
        GoogleServiceAccount.clearCache()
    }

    private val request = ChatRequest("sys", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())
    private val bedrockUrl = AnthropicCloud.Bedrock("us-west-2").baseUrl
    private val vertexUrl = AnthropicCloud.Vertex("my-project", "global").baseUrl

    private fun model(client: HttpClient, baseUrl: String, id: String, key: String = "fake-key") =
        AnthropicChatModel(client, ProviderConfig("p", "P", ApiFormat.ANTHROPIC_MESSAGES, baseUrl, id), key)

    /** The failure [baseUrl] answers with [status] and [body] for model [id], and how many requests went out. */
    private suspend fun failure(baseUrl: String, id: String, status: Int, body: String): Pair<LlmException, Int> {
        val server = ScriptedServer(listOf(status to body))
        val e = assertFailsWith<LlmException> { model(server.client, baseUrl, id).stream(request).toList() }
        return e to server.requests.size
    }

    /** Worded as [text]: once, not retryable, not a key problem, status and body kept. */
    private fun assertWorded(text: LlmErrorText, status: Int, body: String, e: LlmException, sent: Int) {
        assertEquals(text, e.text)
        assertEquals(text.english, e.message)
        assertEquals(status, e.httpStatus)
        assertEquals(body, e.rawBody)
        assertFalse(e.retryable)
        assertEquals(LlmFailure.OTHER, e.kind)
        assertFalse(Failover.rotatesKey(e))
        assertFalse(Failover.switchesNow(e))
        assertFalse("key" in e.message.orEmpty().lowercase(), e.message)
        assertNotEquals(ConnectionProblem.WRONG_KEY, ConnectionVerdict.failed(e, started = false).of(ConnectionCheck.CONNECTION)?.problem)
        assertEquals(1, sent)
    }

    private val profileAws = """{"message":"Invocation of model ID anthropic.claude-opus-5-6 with on-demand throughput isn’t supported. Retry your request with the ID or ARN of an inference profile that contains this model."}"""
    private val profileAnthropic = """{"type":"error","error":{"type":"invalid_request_error","message":"Invocation of model ID anthropic.claude-opus-5-6 with ON-DEMAND THROUGHPUT isn't supported."}}"""
    private val retention = """{"message":"This model is not available under data retention mode 'default'."}"""
    private val retentionAnthropic = """{"type":"error","error":{"type":"invalid_request_error","message":"In order to access this model, your organization or workspace must have data retention enabled."}}"""
    private val sharing = """{"error":{"code":403,"message":"Publisher model claude-opus-5-6 requires data sharing to be enabled for this project and location.","status":"PERMISSION_DENIED"}}"""

    @Test
    fun `a bare Bedrock id says to put global or us in front of it`() = runTest {
        for (body in listOf(profileAws, profileAnthropic)) {
            val (e, sent) = failure(bedrockUrl, "anthropic.claude-opus-5-6", 400, body)
            assertWorded(LlmErrorText(LlmErrorText.Kind.BEDROCK_PROFILE_NEEDED, listOf("anthropic.claude-opus-5-6")), 400, body, e, sent)
        }
        assertEquals(
            "Amazon Bedrock can't run anthropic.claude-opus-5-6 by its bare ID in this region. In Settings → Models and network, put global. (any region) " +
                "or us. (US regions only) in front of the model ID.",
            LlmErrorText(LlmErrorText.Kind.BEDROCK_PROFILE_NEEDED, listOf("anthropic.claude-opus-5-6")).english,
        )
        // A mantle model's bare id gets the same words.
        val (mantle, _) = failure(bedrockUrl, "anthropic.claude-opus-5-5", 400, profileAws)
        assertEquals(LlmErrorText.Kind.BEDROCK_PROFILE_NEEDED, mantle.text?.kind)
    }

    @Test
    fun `Bedrock's data retention says to set aws_review in the region, and what AWS then keeps`() = runTest {
        val wanted = LlmErrorText(LlmErrorText.Kind.BEDROCK_DATA_RETENTION, listOf("global.anthropic.claude-opus-5-6", "us-west-2", "aws bedrock put-account-data-retention --mode aws_review --region us-west-2"))
        val validation = """{"message":"Model access requires data retention mode aws_review (ValidationException)"}"""
        // Also Anthropic's own words passed through: the Claude Console's setting doesn't apply on Bedrock.
        for (body in listOf(retention, validation, retentionAnthropic)) {
            val (e, sent) = failure(bedrockUrl, "global.anthropic.claude-opus-5-6", 400, body)
            assertWorded(wanted, 400, body, e, sent)
        }
        assertEquals(
            "global.anthropic.claude-opus-5-6 needs Amazon Bedrock's data retention mode set to aws_review in us-west-2. AWS then keeps prompts " +
                "and replies for up to 30 days and may review them. Claude Opus 5.5 works without it. To set it, run: " +
                "aws bedrock put-account-data-retention --mode aws_review --region us-west-2",
            wanted.english,
        )
        // Mantle keeps its own setting, which the AWS CLI's command doesn't change.
        val (mantle, _) = failure(bedrockUrl, "anthropic.claude-fable-5-1", 400, retention)
        val message = mantle.message.orEmpty()
        assertTrue(
            message.endsWith(
                "To set it, run: curl -X PUT https://bedrock-mantle.us-west-2.api.aws/v1/data_retention -H \"x-api-key: \$BEDROCK_API_KEY\" " +
                    "-H \"Content-Type: application/json\" -d '{\"mode\": \"aws_review\"}'",
            ),
            message,
        )
        assertFalse("put-account-data-retention" in message, message)
    }

    @Test
    fun `Vertex's data sharing says what to switch on and what Anthropic then sees`() = runTest {
        val (e, sent) = failure(vertexUrl, "claude-opus-5-6", 403, sharing)
        val wanted = LlmErrorText(LlmErrorText.Kind.VERTEX_DATA_SHARING, listOf("claude-opus-5-6", "global"))
        assertWorded(wanted, 403, sharing, e, sent)
        assertEquals(
            "claude-opus-5-6 needs data sharing with Anthropic, and it's off. It gives Anthropic access to the prompts and replies for this model. " +
                "To turn it on, enable the model in Google Cloud's Model Garden, then send Google's setPublisherModelConfig request for the " +
                "location global with dataSharingEnabledProvider set to ANTHROPIC. Claude Opus 5.5 doesn't need it.",
            e.message,
        )
    }

    @Test
    fun `Anthropic's own data retention words stay as they were on its API and a gateway`() = runTest {
        for (host in listOf("https://api.anthropic.com", "https://gateway.example.com")) {
            val (e, _) = failure(host, "claude-opus-5-6", 400, retentionAnthropic)
            assertEquals(LlmErrorText(LlmErrorText.Kind.DATA_RETENTION, listOf("claude-opus-5-6")), e.text, host)
        }
        // Vertex passes it through too.
        assertEquals(LlmErrorText.Kind.DATA_RETENTION, failure(vertexUrl, "claude-opus-5-6", 400, retentionAnthropic).first.text?.kind)
    }

    @Test
    fun `look-alike errors keep their old meaning`() = runTest {
        val throttled = """{"message":"Too many tokens for on-demand throughput, please wait before trying again."}"""
        val cases = listOf(
            // Not Bedrock: the same words are someone else's.
            Triple("https://api.anthropic.com", 400, profileAws),
            Triple("https://gateway.example.com", 400, profileAws),
            Triple(vertexUrl, 400, profileAws),
            Triple("https://gateway.example.com", 400, retention),
            Triple(vertexUrl, 400, retention),
            // Bedrock, but not a 400.
            Triple(bedrockUrl, 429, throttled),
            Triple(bedrockUrl, 403, retention),
            Triple(bedrockUrl, 403, sharing),
            // Data sharing: only Vertex's 403.
            Triple(vertexUrl, 400, sharing),
            Triple("https://api.anthropic.com", 403, sharing),
            Triple(vertexUrl, 403, """{"error":{"code":403,"message":"Permission 'aiplatform.endpoints.predict' denied.","status":"PERMISSION_DENIED"}}"""),
            Triple(bedrockUrl, 400, """{"message":"max_tokens: must be at most 128000"}"""),
        )
        val worded = setOf(
            LlmErrorText.Kind.BEDROCK_PROFILE_NEEDED, LlmErrorText.Kind.BEDROCK_DATA_RETENTION, LlmErrorText.Kind.VERTEX_DATA_SHARING, LlmErrorText.Kind.DATA_RETENTION,
        )
        for ((host, status, body) in cases) {
            val (e, _) = failure(host, "claude-opus-5-6", status, body)
            assertFalse(e.text?.kind in worded, "$host $status $body: ${e.text}")
            assertEquals(httpError("Anthropic", status, body).kind, e.kind, "$host $status")
        }
        // A plain 403 is still a key problem, a 429 still a rate limit.
        assertEquals(LlmFailure.AUTH, failure(vertexUrl, "claude-opus-5-6", 403, cases[10].third).first.kind)
        assertEquals(LlmFailure.RATE_LIMIT, failure(bedrockUrl, "anthropic.claude-opus-5-5", 429, throttled).first.kind)
    }

    @Test
    fun `a pool of keys doesn't rotate on them, and Vertex mints no new token`() = runTest {
        for ((url, id, reply) in listOf(
            Triple(bedrockUrl, "anthropic.claude-opus-5-6", 400 to profileAws),
            Triple(bedrockUrl, "global.anthropic.claude-fable-5-2", 400 to retention),
            Triple(vertexUrl, "claude-opus-5-6", 403 to sharing),
        )) {
            val server = ScriptedServer(listOf(reply))
            val keys = listOf("fake-key-a", "fake-key-b")
            val pooled = KeyPoolChatModel(ApiFormat.ANTHROPIC_MESSAGES, "p", keys, KeyPool()) { model(server.client, url, id, it) }
            val e = assertFailsWith<LlmException> { pooled.stream(request).toList() }
            assertEquals(LlmFailure.OTHER, e.kind, id)
            assertEquals(1, server.requests.size, id)
        }

        val requests = mutableListOf<HttpRequestData>()
        val client = HttpClient(
            MockEngine { r ->
                requests += r
                if (r.url.host == "oauth2.googleapis.com") {
                    respond("""{"access_token":"tok-1","expires_in":3599}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond(sharing, HttpStatusCode.Forbidden, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            },
        )
        val e = assertFailsWith<LlmException> { model(client, vertexUrl, "claude-opus-5-6", serviceAccount()).stream(request).toList() }
        assertEquals(LlmErrorText.Kind.VERTEX_DATA_SHARING, e.text?.kind)
        assertEquals(1, requests.count { it.url.host == "oauth2.googleapis.com" })
        assertEquals(1, requests.count { it.url.host != "oauth2.googleapis.com" })
        assertNull(e.retryAfterMs)
    }

    private fun serviceAccount(): String {
        val pair = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pem = "-----BEGIN PRIVATE KEY-----\n" + java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.private.encoded) + "\n-----END PRIVATE KEY-----\n"
        return buildJsonObject {
            put("type", "service_account")
            put("project_id", "my-project")
            put("private_key_id", "kid-1")
            put("private_key", pem)
            put("client_email", "locus@my-project.iam.gserviceaccount.com")
            put("token_uri", GoogleServiceAccount.TOKEN_URI)
        }.toString()
    }
}
