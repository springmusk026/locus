package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.SettingsDestination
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fields the user added to a provider (#898): in the request of every API, hidden from the viewer, named when refused. */
class AddedFieldsChatModelTest {
    @BeforeTest
    @AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private val request = ChatRequest("You are Locus.", listOf(Message("u1", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())
    private fun json(text: String) = LlmJson.parseToJsonElement(text).jsonObject

    private fun config(format: ApiFormat) = when (format) {
        ApiFormat.ANTHROPIC_MESSAGES -> ProviderConfig("p", "Claude", format, "https://api.anthropic.com", "claude-opus-5-5", effort = "high")
        ApiFormat.OPENAI_CHAT -> ProviderConfig("p", "Router", format, "https://openrouter.ai/api/v1", "x/y", effort = "high")
        ApiFormat.GEMINI -> ProviderConfig("p", "Gemini", format, "https://generativelanguage.googleapis.com/v1beta", "gemini-4-neon", effort = "high")
        else -> ProviderConfig("p", "OpenAI", format, "https://api.openai.com/v1", "gpt-6", effort = "high")
    }

    private fun model(engine: RecordingEngine, format: ApiFormat, fields: JsonObject = NO_FIELDS) =
        ChatModels.create(engine.client, config(format), "key", bearer = { "token" }, fields = fields)

    private fun sent(format: ApiFormat, fields: JsonObject): JsonObject {
        val engine = RecordingEngine(body = "")
        runTest { runCatching { model(engine, format, fields).stream(request).toList() } }
        return json(engine.lastBody())
    }

    private val added = mapOf(
        ApiFormat.ANTHROPIC_MESSAGES to """{"metadata":{"user_id":"u-1"},"output_config":{"format":{"type":"text"}}}""",
        ApiFormat.OPENAI_CHAT to """{"provider":{"order":["a","b"],"allow_fallbacks":false},"stream_options":{"include_obfuscation":false}}""",
        ApiFormat.OPENAI_RESPONSES to """{"service_tier":"flex","metadata":{"team":"x"}}""",
        ApiFormat.GEMINI to """{"labels":{"team":"x"},"generationConfig":{"topP":0.5}}""",
    )

    @Test
    fun `every API gets the fields after its own, which stay as they are`() {
        for ((format, text) in added) {
            val fields = json(text)
            val plain = sent(format, NO_FIELDS)
            val body = sent(format, fields)
            assertEquals(plain.keys.toList(), body.keys.toList().take(plain.size), "$format")
            for ((name, value) in fields) {
                val own = plain[name] as? JsonObject
                assertEquals(if (own == null) value else JsonObject(own + value.jsonObject), body[name], "$format $name")
            }
            assertEquals(plain - fields.keys, body - fields.keys, "$format")
        }
    }

    @Test
    fun `a ChatGPT sign-in gets none`() = assertEquals(sent(ApiFormat.CHATGPT, NO_FIELDS), sent(ApiFormat.CHATGPT, json("""{"metadata":{}}""")))

    @Test
    fun `what was sent shows the names and never a value, through every wrapper`() {
        val engine = RecordingEngine(body = "")
        val fields = json("""{"provider":{"order":["secret-one"]},"stream_options":{"include_obfuscation":"secret-two"}}""")
        val pool = KeyPoolChatModel(ApiFormat.OPENAI_CHAT, "p", listOf("k1", "k2"), KeyPool()) { model(engine, ApiFormat.OPENAI_CHAT, fields) }
        val wrapped = InterruptOnNetworkSwitch(RetirementAwareChatModel(pool, "https://openrouter.ai/api/v1", "x/y"), NetworkSwitches())
        val shown = checkNotNull(wrapped.wireBody(request))
        assertFalse("secret-" in shown.toString())
        assertEquals("\"[hidden]\"", shown["provider"].toString())
        assertEquals("""{"include_usage":true,"include_obfuscation":"[hidden]"}""", shown["stream_options"].toString())
        assertEquals(sent(ApiFormat.OPENAI_CHAT, NO_FIELDS) - "stream_options", shown - "provider" - "stream_options")
    }

    private fun refused(format: ApiFormat, fields: String, body: String, status: HttpStatusCode = HttpStatusCode.BadRequest): LlmException {
        var error: LlmException? = null
        runTest { error = assertFailsWith<LlmException> { model(RecordingEngine(status, body), format, json(fields)).stream(request).toList() } }
        return error!!
    }

    @Test
    fun `a refusal that names an added field says so and links to Models`() {
        val cases = listOf(
            Triple(ApiFormat.ANTHROPIC_MESSAGES, """{"foo":1}""", """{"type":"error","error":{"type":"invalid_request_error","message":"foo: Extra inputs are not permitted"}}""") to "foo",
            Triple(ApiFormat.ANTHROPIC_MESSAGES, """{"temperature":0.2}""", """{"error":{"type":"invalid_request_error","message":"`temperature` may only be set to 1 when thinking is enabled."}}""") to "temperature",
            Triple(ApiFormat.ANTHROPIC_MESSAGES, """{"output_config":{"format":1}}""", """{"error":{"type":"invalid_request_error","message":"output_config.format: Input should be an object"}}""") to "output_config.format",
            Triple(ApiFormat.OPENAI_CHAT, """{"user":"u"}""", """{"error":{"message":"Unrecognized request argument supplied: user","param":null}}""") to "user",
            Triple(ApiFormat.OPENAI_CHAT, """{"provider":{"order":"a"}}""", """{"error":{"message":"provider.order: Expected array, received string","code":400}}""") to "provider",
            Triple(ApiFormat.OPENAI_RESPONSES, """{"service_tier":"x"}""", """{"error":{"message":"Invalid value: 'x'.","param":"service_tier","code":"invalid_value"}}""") to "service_tier",
            Triple(ApiFormat.GEMINI, """{"generationConfig":{"responseSchema":1}}""", """{"error":{"code":400,"message":"Invalid JSON payload received. Unknown name \"response_schema\" at 'generation_config': Cannot find field.","status":"INVALID_ARGUMENT"}}""") to "generationConfig.responseSchema",
        )
        for ((case, field) in cases) {
            val e = refused(case.first, case.second, case.third)
            assertEquals(LlmErrorText.Kind.FIELD_REFUSED, e.text?.kind, case.third)
            assertEquals(field, e.text?.values?.get(1))
            assertEquals(e.text?.english, e.message)
            assertEquals(SettingsDestination.Models, SettingsDestination.inText(e.message))
            assertEquals(400, e.httpStatus)
            assertFalse(e.retryable)
        }
    }

    @Test
    fun `a validation list names the field too`() {
        val e = refused(
            ApiFormat.OPENAI_CHAT, """{"top_k":"x"}""",
            """{"detail":[{"loc":["body","top_k"],"msg":"Input should be a valid integer","type":"int_parsing","input":"x"}]}""", HttpStatusCode.UnprocessableEntity,
        )
        assertEquals("top_k", e.text?.values?.get(1))
    }

    @Test
    fun `an error that only mentions the word is the error it was`() {
        fun named(fields: String, body: String) = AddedFieldRefusal.named(body, json(fields), ApiFormat.OPENAI_CHAT)
        assertNull(named("""{"provider":{}}""", """{"error":{"message":"The provider returned an unsupported response."}}"""))
        assertNull(named("""{"user":"u"}""", """{"error":{"message":"messages.2.content.user: Extra inputs are not permitted"}}"""))
        assertNull(named("""{"user":"u"}""", """{"error":{"message":"tools[0].function.parameters: property 'user' is not allowed"}}"""))
        assertNull(named("""{"stop":"u"}""", """{"error":{"message":"Your prompt was too long, so we had to stop. That's not allowed."}}"""))
        assertNull(named("""{"stop":"u"}""", ""))
        // Another status keeps its own words.
        assertEquals(LlmErrorText.Kind.PROVIDER_WORDS, refused(ApiFormat.OPENAI_CHAT, """{"user":"u"}""", """{"error":{"message":"user: bad"}}""", HttpStatusCode.NotFound).text?.kind)
    }

    @Test
    fun `Bedrock signs the request with the fields in it`() {
        val engine = RecordingEngine(body = "")
        val bedrock = ProviderConfig("p", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, "https://bedrock-mantle.eu-central-1.api.aws/anthropic", "anthropic.claude-opus-5-5")
        val keys = dev.locus.core.model.CloudSecrets.awsKeys("AKIDFAKEFAKEFAKE", "fake-secret-access-key", "fake-session-token")
        runTest { runCatching { ChatModels.create(engine.client, bedrock, keys, fields = json("""{"metadata":{"user_id":"u-1"}}""")).stream(request).toList() } }
        val sent = engine.requests.last()
        assertTrue("u-1" in engine.lastBody())
        val now = java.time.LocalDateTime.parse(sent.headers["x-amz-date"], java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")).toInstant(java.time.ZoneOffset.UTC)
        val credentials = AwsCredentials("AKIDFAKEFAKEFAKE", "fake-secret-access-key", "fake-session-token")
        val expected = SigV4.sign("POST", sent.url.encodedPath, mapOf("host" to sent.url.host), engine.lastBody().toByteArray(), credentials, "eu-central-1", "bedrock-mantle", now)
        assertEquals(expected["Authorization"], sent.headers["Authorization"])
    }
}
