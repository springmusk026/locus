package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.CloudSecrets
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
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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

    // ---- A Vertex 401 and a new token (#326) -------------------------------------------------------

    /** Google's token endpoint mints `tok-1`, `tok-2`, …; Vertex answers [vertexStatuses] in turn, then 200. */
    private inner class CloudEngine(vararg vertexStatuses: Int) {
        private val statuses = vertexStatuses.toMutableList()
        val requests = mutableListOf<HttpRequestData>()
        val modelRequests get() = requests.filter { it.url.host != "oauth2.googleapis.com" }
        val tokenRequests get() = requests.filter { it.url.host == "oauth2.googleapis.com" }
        val client = HttpClient(
            MockEngine { r ->
                requests += r
                if (r.url.host == "oauth2.googleapis.com") {
                    respond("""{"access_token":"tok-${tokenRequests.size}","expires_in":3599}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    val status = statuses.removeFirstOrNull() ?: 200
                    if (status == 200) {
                        respond(ByteReadChannel(done), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                    } else {
                        respond("""{"error":{"code":$status,"message":"Request had invalid authentication credentials.","status":"UNAUTHENTICATED"}}""", HttpStatusCode.fromValue(status))
                    }
                }
            },
        )
    }

    @Test
    fun `a 401 from Vertex drops the minted token and tries once more with a new one`() = runTest {
        val engine = CloudEngine(401)
        AnthropicChatModel(engine.client, vertex, Keys.serviceAccount).stream(request).toList()
        assertEquals(listOf("Bearer tok-1", "Bearer tok-2"), engine.modelRequests.map { it.headers[HttpHeaders.Authorization] })
        assertEquals(2, engine.tokenRequests.size)
    }

    @Test
    fun `a second 401 is the error, without a third try`() = runTest {
        val engine = CloudEngine(401, 401, 401)
        val e = runCatching { AnthropicChatModel(engine.client, vertex, Keys.serviceAccount).stream(request).toList() }.exceptionOrNull()
        assertIs<LlmException>(e)
        assertEquals(401, e.httpStatus)
        assertEquals(2, engine.modelRequests.size)
        assertEquals(2, engine.tokenRequests.size)
    }

    @Test
    fun `a 401 for a pasted token or a Bedrock key isn't tried again`() = runTest {
        for ((config, key) in listOf(vertex to "fake-access-token", bedrock to "fake-bedrock-key")) {
            val engine = CloudEngine(401, 401)
            val e = runCatching { AnthropicChatModel(engine.client, config, key).stream(request).toList() }.exceptionOrNull()
            assertIs<LlmException>(e)
            assertEquals(1, engine.modelRequests.size, config.name)
            assertTrue(engine.tokenRequests.isEmpty())
        }
    }

    // ---- Credentials that can't go in a header (#326) ----------------------------------------------

    /** Neither [parts] nor the whole value is in any message or string of [e] and its causes. */
    private fun assertNotQuoted(e: Throwable?, vararg parts: String) {
        assertIs<LlmException>(e)
        assertEquals(LlmFailure.AUTH, e.kind)
        for (t in generateSequence<Throwable>(e) { it.cause }) {
            for (p in parts.toList() + parts.joinToString("\n")) {
                assertFalse(p in t.message.orEmpty(), "quoted in ${t::class.simpleName}: ${t.message}")
                assertFalse(p in t.toString(), "quoted in ${t::class.simpleName}: $t")
            }
        }
    }

    @Test
    fun `keys saved with a line break, before typed keys were cleaned, are sent on one line`() = runTest {
        val token = listOf("IQoJfakeSessionFirstHalf0123", "fakeSessionSecondHalf4567")
        val stored = buildJsonObject {
            put(CloudSecrets.ACCESS_KEY_ID, " AKIAFAKE\nFAKEFAKEFAKE ")
            put(CloudSecrets.SECRET_ACCESS_KEY, "fakeSecretAccess\r\nKey0123456789")
            put(CloudSecrets.SESSION_TOKEN, token.joinToString("\n"))
        }.toString()
        val signed = RecordingEngine(body = done)
        AnthropicChatModel(signed.client, bedrock, stored).stream(request).toList()
        assertEquals(token.joinToString(""), signed.requests.single().headers["x-amz-security-token"])
        assertTrue(signed.requests.single().headers[HttpHeaders.Authorization].orEmpty().startsWith("AWS4-HMAC-SHA256 Credential=AKIAFAKEFAKEFAKEFAKE/"))
        // Signed with the cleaned secret: the same request as with keys saved on one line.
        val clean = CloudSecrets.awsKeys("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789", token.joinToString(""))
        val now = java.time.Instant.parse("2026-12-19T00:00:00Z")
        val cloud = dev.locus.core.model.AnthropicCloud.Bedrock("eu-central-1")
        assertEquals(
            AnthropicCloudAuth.headers(signed.client, cloud, clean, byteArrayOf(1), now),
            AnthropicCloudAuth.headers(signed.client, cloud, stored, byteArrayOf(1), now),
        )

        for ((config, secret, sent) in listOf(
            Triple(bedrock, "ABSKfakeFirstHalfOfTheKey0123\nfakeSecondHalfOfTheKey4567\n", "Bearer ABSKfakeFirstHalfOfTheKey0123fakeSecondHalfOfTheKey4567"),
            Triple(vertex, "ya29.fakeFirstHalfOfTheToken\r\nfakeSecondHalf0123", "Bearer ya29.fakeFirstHalfOfTheTokenfakeSecondHalf0123"),
        )) {
            val engine = RecordingEngine(body = done)
            AnthropicChatModel(engine.client, config, secret).stream(request).toList()
            assertEquals(sent, engine.requests.single().headers[HttpHeaders.Authorization])
        }
    }

    @Test
    fun `a saved key with a character cleaning can't remove is refused without being quoted`() = runTest {
        val stored = buildJsonObject {
            put(CloudSecrets.ACCESS_KEY_ID, "AKIAFAKEFAKEFAKEFAKE")
            put(CloudSecrets.SECRET_ACCESS_KEY, "fakeSecretAccessKey0123456789")
            put(CloudSecrets.SESSION_TOKEN, "IQoJfakeSession\u200bHalf0123")
        }.toString()
        val cases = listOf(
            Triple(bedrock, "ABSKfake\u00e9key0123456789", listOf("ABSKfake\u00e9key0123456789")),
            Triple(bedrock, stored, listOf("IQoJfakeSession\u200bHalf0123", "IQoJfakeSession")),
            Triple(vertex, "ya29.fake\u200btoken0123", listOf("ya29.fake\u200btoken0123")),
        )
        for ((config, secret, parts) in cases) {
            val engine = RecordingEngine(body = done)
            val e = runCatching { AnthropicChatModel(engine.client, config, secret).stream(request).toList() }.exceptionOrNull()
            assertNotQuoted(e, *parts.toTypedArray())
            assertTrue(engine.requests.isEmpty(), "nothing was sent")
        }
    }

    @Test
    fun `only printable ASCII header values pass`() {
        val cloud = dev.locus.core.model.AnthropicCloud.Bedrock("us-east-1")
        val ok = mapOf("Authorization" to "Bearer fake ~!", "x-amz-date" to "20261219T000000Z")
        assertEquals(ok, AnthropicCloudAuth.sendable(cloud, ok))
        for (bad in listOf("a\nb", "a\tb", "a\u007fb", "a\u00a0b", "a\u200bb")) {
            runCatching { AnthropicCloudAuth.sendable(cloud, mapOf("x-amz-security-token" to bad)) }.exceptionOrNull().let { assertNotQuoted(it, bad) }
        }
    }

    private object Keys {
        val serviceAccount: String by lazy {
            val pair = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val pem = "-----BEGIN PRIVATE KEY-----\n" + java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.private.encoded) + "\n-----END PRIVATE KEY-----\n"
            buildJsonObject {
                put("type", "service_account")
                put("project_id", "my-project")
                put("private_key_id", "kid-1")
                put("private_key", pem)
                put("client_email", "locus@my-project.iam.gserviceaccount.com")
                put("token_uri", GoogleServiceAccount.TOKEN_URI)
            }.toString()
        }
    }
}
