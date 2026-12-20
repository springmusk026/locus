package dev.locus.core.llm

import dev.locus.core.llm.CheckOutcome.FAIL
import dev.locus.core.llm.CheckOutcome.PASS
import dev.locus.core.llm.CheckOutcome.SKIPPED
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Test connection through each HTTP adapter (MockEngine, fake keys): a passing reply, a refused key, a missing model,
 * a reply without usage, a text-only reply and refused tools, each read into the same checks. On real time
 * (runBlocking): the test's own time limit would fire at once on runTest's virtual clock while MockEngine answers.
 */
class ConnectionTestAdaptersTest {
    @BeforeTest
    @AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    /** One adapter's wire: how to build it, and its replies for each case. */
    private class Adapter(
        val name: String,
        val make: (HttpClient) -> ChatModel,
        val pass: String,
        val noUsage: String,
        val textOnly: String,
        val modelMissing: Pair<Int, String>,
        val toolsRefused: Pair<Int, String>,
    )

    private val pingArgs = """{\"echo\":\"ok\"}"""

    private fun chatSse(withCall: Boolean, withUsage: Boolean) = sse(
        *listOfNotNull(
            if (withCall) {
                null to """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"ping","arguments":"$pingArgs"}}]}}]}"""
            } else {
                null to """{"choices":[{"delta":{"content":"ok"}}]}"""
            },
            null to """{"choices":[{"delta":{},"finish_reason":"${if (withCall) "tool_calls" else "stop"}"}]}""",
            (null to """{"choices":[],"usage":{"prompt_tokens":60,"completion_tokens":7,"total_tokens":67}}""").takeIf { withUsage },
            null to "[DONE]",
        ).toTypedArray(),
    )

    private val azureConfig = ProviderConfig("az", "Azure OpenAI", ApiFormat.OPENAI_CHAT, "https://res.openai.azure.com/openai/v1", "my-deployment", maxOutputTokens = 512)

    private val openAiChat = Adapter(
        "OpenAI Chat Completions",
        { OpenAiChatModel(it, ProviderConfig("o", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "some/model"), "fake-key") },
        pass = chatSse(withCall = true, withUsage = true),
        noUsage = chatSse(withCall = true, withUsage = false),
        textOnly = chatSse(withCall = false, withUsage = true),
        modelMissing = 404 to """{"error":{"message":"The model `nope` does not exist or you do not have access to it.","type":"invalid_request_error","param":null,"code":"model_not_found"}}""",
        toolsRefused = 400 to """{"error":{"message":"registry.ollama.ai/library/gemma3:1b does not support tools","type":"api_error"}}""",
    )

    private val azure = Adapter(
        "Azure OpenAI",
        { OpenAiChatModel(it, azureConfig, "fake-key") },
        pass = chatSse(withCall = true, withUsage = true),
        noUsage = chatSse(withCall = true, withUsage = false),
        textOnly = chatSse(withCall = false, withUsage = true),
        modelMissing = 404 to """{"error":{"code":"DeploymentNotFound","message":"The API deployment for this resource does not exist. If you created the deployment within the last 5 minutes, please wait a moment and try again."}}""",
        toolsRefused = 400 to """{"error":{"message":"Unrecognized request argument supplied: tools","type":"invalid_request_error","param":null,"code":null}}""",
    )

    private fun anthropicSse(withCall: Boolean, withUsage: Boolean): String {
        val usageStart = if (withUsage) ""","usage":{"input_tokens":80,"output_tokens":1}""" else ""
        val block = if (withCall) {
            listOf(
                "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"ping","input":{}}}""",
                "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"$pingArgs"}}""",
            )
        } else {
            listOf(
                "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
            )
        }
        val usageEnd = if (withUsage) ""","usage":{"output_tokens":20}""" else ""
        return sse(
            "message_start" to """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[]$usageStart}}""",
            *block.toTypedArray(),
            "content_block_stop" to """{"type":"content_block_stop","index":0}""",
            "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"${if (withCall) "tool_use" else "end_turn"}"}$usageEnd}""",
            "message_stop" to """{"type":"message_stop"}""",
        )
    }

    private val anthropic = Adapter(
        "Anthropic Messages",
        { AnthropicChatModel(it, ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"), "fake-key") },
        pass = anthropicSse(withCall = true, withUsage = true),
        noUsage = anthropicSse(withCall = true, withUsage = false),
        textOnly = anthropicSse(withCall = false, withUsage = true),
        modelMissing = 404 to """{"type":"error","error":{"type":"not_found_error","message":"model: claude-nope"}}""",
        toolsRefused = 400 to """{"type":"error","error":{"type":"invalid_request_error","message":"tools: this model does not support tool use"}}""",
    )

    private val bedrock = Adapter(
        "Claude on Amazon Bedrock",
        { AnthropicChatModel(it, ProviderConfig("b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, "https://bedrock-mantle.us-east-1.api.aws/anthropic", "anthropic.claude-opus-5-5"), "fake-bedrock-key") },
        pass = anthropicSse(withCall = true, withUsage = true),
        noUsage = anthropicSse(withCall = true, withUsage = false),
        textOnly = anthropicSse(withCall = false, withUsage = true),
        modelMissing = 404 to """{"type":"error","error":{"type":"not_found_error","message":"model: anthropic.claude-nope"}}""",
        toolsRefused = 400 to """{"type":"error","error":{"type":"invalid_request_error","message":"tools: this model does not support tool use"}}""",
    )

    private val vertex = Adapter(
        "Claude on Google Vertex AI",
        {
            val config = ProviderConfig("v", "Vertex", ApiFormat.ANTHROPIC_MESSAGES, "https://aiplatform.googleapis.com/v1/projects/my-project/locations/global/publishers/anthropic/models", "claude-opus-5-5")
            AnthropicChatModel(it, config, "fake-access-token")
        },
        pass = anthropicSse(withCall = true, withUsage = true),
        noUsage = anthropicSse(withCall = true, withUsage = false),
        textOnly = anthropicSse(withCall = false, withUsage = true),
        modelMissing = 404 to """{"error":{"code":404,"message":"Publisher Model `projects/my-project/locations/global/publishers/anthropic/models/claude-nope` was not found or your project does not have access to it.","status":"NOT_FOUND"}}""",
        toolsRefused = 400 to """{"type":"error","error":{"type":"invalid_request_error","message":"tools: this model does not support tool use"}}""",
    )

    private fun geminiSse(withCall: Boolean, withUsage: Boolean): String {
        val part = if (withCall) """{"functionCall":{"name":"ping","args":{"echo":"ok"}}}""" else """{"text":"ok"}"""
        val usage = if (withUsage) ""","usageMetadata":{"promptTokenCount":50,"candidatesTokenCount":5,"totalTokenCount":55}""" else ""
        return sse(null to """{"candidates":[{"content":{"role":"model","parts":[$part]},"finishReason":"STOP"}]$usage}""")
    }

    private val gemini = Adapter(
        "Gemini API",
        { GeminiChatModel(it, ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-4-neon"), "fake-key") },
        pass = geminiSse(withCall = true, withUsage = true),
        noUsage = geminiSse(withCall = true, withUsage = false),
        textOnly = geminiSse(withCall = false, withUsage = true),
        modelMissing = 404 to """{"error":{"code":404,"message":"models/gemini-nope is not found for API version v1beta, or is not supported for generateContent.","status":"NOT_FOUND"}}""",
        toolsRefused = 400 to """{"error":{"code":400,"message":"Function calling is not enabled for models/gemma-3-1b-it","status":"INVALID_ARGUMENT"}}""",
    )

    private fun responsesSse(withCall: Boolean, withUsage: Boolean): String {
        val item = if (withCall) {
            """{"id":"fc_1","type":"function_call","call_id":"call_1","name":"ping","arguments":"$pingArgs","status":"completed"}"""
        } else {
            """{"id":"msg_1","type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"ok","annotations":[]}]}"""
        }
        val usage = if (withUsage) ""","usage":{"input_tokens":70,"output_tokens":9,"total_tokens":79}""" else ""
        return sse(
            null to """{"type":"response.created","sequence_number":0,"response":{"id":"resp_1","status":"in_progress","output":[]}}""",
            null to """{"type":"response.completed","sequence_number":1,"response":{"id":"resp_1","status":"completed","output":[$item]$usage}}""",
        )
    }

    private val responses = Adapter(
        "OpenAI Responses",
        { OpenAiResponsesModel(it, ProviderConfig("r", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6"), apiKey = "fake-key") },
        pass = responsesSse(withCall = true, withUsage = true),
        noUsage = responsesSse(withCall = true, withUsage = false),
        textOnly = responsesSse(withCall = false, withUsage = true),
        modelMissing = 400 to """{"error":{"message":"The requested model 'gpt-nope' does not exist.","type":"invalid_request_error","param":"model","code":"model_not_found"}}""",
        toolsRefused = 400 to """{"error":{"message":"Tools are not supported with this model.","type":"invalid_request_error","param":"tools","code":null}}""",
    )

    private val adapters = listOf(openAiChat, azure, anthropic, bedrock, vertex, gemini, responses)

    private suspend fun Adapter.run(body: String, status: HttpStatusCode = HttpStatusCode.OK): Pair<ConnectionReport, RecordingEngine> {
        val engine = RecordingEngine(status, body)
        return ConnectionTest.run(make(engine.client)) to engine
    }

    private fun ConnectionReport.outcomes() = checks.map { it.outcome }

    @Test
    fun `a streamed tool call with usage passes every check`() = runBlocking<Unit> {
        adapters.forEach { a ->
            RejectedFields.clear()
            val (report, engine) = a.run(a.pass)
            assertTrue(report.passed, "${a.name}: $report")
            assertEquals(ConnectionCheck.entries, report.checks.map { it.check })
            assertTrue(report.of(ConnectionCheck.USAGE)!!.usage!!.input > 0, a.name)
            // One model request (Anthropic may also read the model's capabilities), and it's the small, uncached one.
            assertEquals(1, engine.requests.count { it.method == io.ktor.http.HttpMethod.Post }, a.name)
            val body = engine.lastBody()
            assertTrue("\"ping\"" in body, a.name)
            assertFalse("cache_control" in body, a.name)
        }
    }

    @Test
    fun `a refused key fails the connection and skips the rest`() = runBlocking<Unit> {
        adapters.forEach { a ->
            RejectedFields.clear()
            val (report, _) = a.run("""{"error":{"message":"Incorrect API key provided.","type":"invalid_request_error","code":"invalid_api_key"}}""", HttpStatusCode.Unauthorized)
            assertEquals(listOf(FAIL, SKIPPED, SKIPPED, SKIPPED), report.outcomes(), a.name)
            assertEquals(ConnectionProblem.WRONG_KEY, report.checks[0].problem, a.name)
            assertEquals(401, report.checks[0].status, a.name)
        }
    }

    @Test
    fun `a missing model or deployment is named as such`() = runBlocking<Unit> {
        adapters.forEach { a ->
            RejectedFields.clear()
            val (report, _) = a.run(a.modelMissing.second, HttpStatusCode.fromValue(a.modelMissing.first))
            assertEquals(listOf(FAIL, SKIPPED, SKIPPED, SKIPPED), report.outcomes(), a.name)
            assertEquals(ConnectionProblem.MODEL_NOT_FOUND, report.checks[0].problem, a.name)
        }
    }

    @Test
    fun `a reply without usage fails only the usage check`() = runBlocking<Unit> {
        adapters.forEach { a ->
            RejectedFields.clear()
            val (report, _) = a.run(a.noUsage)
            assertEquals(listOf(PASS, PASS, FAIL, PASS), report.outcomes(), "${a.name}: $report")
            assertEquals(ConnectionProblem.NO_USAGE, report.of(ConnectionCheck.USAGE)!!.problem, a.name)
        }
    }

    @Test
    fun `a text reply instead of the call fails the tool check`() = runBlocking<Unit> {
        adapters.forEach { a ->
            RejectedFields.clear()
            val (report, _) = a.run(a.textOnly)
            assertEquals(listOf(PASS, PASS, PASS, FAIL), report.outcomes(), "${a.name}: $report")
            assertEquals(ConnectionProblem.TOOL_NOT_CALLED, report.of(ConnectionCheck.TOOLS)!!.problem, a.name)
        }
    }

    @Test
    fun `tools refused by the provider fail the tool check, with streaming and usage not run`() = runBlocking<Unit> {
        adapters.forEach { a ->
            RejectedFields.clear()
            val (report, _) = a.run(a.toolsRefused.second, HttpStatusCode.fromValue(a.toolsRefused.first))
            assertEquals(listOf(PASS, SKIPPED, SKIPPED, FAIL), report.outcomes(), "${a.name}: $report")
            val tools = report.of(ConnectionCheck.TOOLS)!!
            assertEquals(ConnectionProblem.TOOLS_UNSUPPORTED, tools.problem, a.name)
            assertEquals(a.toolsRefused.first, tools.status, a.name)
        }
    }

    @Test
    fun `Azure is tested on the v1 address with its api-key and the deployment as the model`() = runBlocking<Unit> {
        val (report, engine) = azure.run(azure.pass)
        assertTrue(report.passed)
        val sent = engine.requests.single()
        assertEquals("https://res.openai.azure.com/openai/v1/chat/completions", sent.url.toString())
        assertEquals("fake-key", sent.headers["api-key"])
        assertNull(sent.headers["Authorization"])
        val body = LlmJson.parseToJsonElement(engine.lastBody()).jsonObject
        assertEquals("my-deployment", body["model"]!!.jsonPrimitive.content)
        assertEquals("ping", body["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `Chat Completions caps the test's output on OpenAI and Azure, and sends no cap to other hosts`() = runBlocking<Unit> {
        fun cap(engine: RecordingEngine) = LlmJson.parseToJsonElement(engine.lastBody()).jsonObject["max_completion_tokens"]?.jsonPrimitive?.content
        // Azure: the saved cap, lower than the test's.
        assertEquals("512", cap(azure.run(azure.pass).second))
        val engine = RecordingEngine(HttpStatusCode.OK, openAiChat.pass)
        val openAi = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "o3", maxOutputTokens = 64_000)
        ConnectionTest.run(OpenAiChatModel(engine.client, ConnectionTest.configFor(openAi), "fake-key"))
        assertEquals(ConnectionTest.MAX_OUTPUT_TOKENS.toString(), cap(engine))
        // OpenRouter and local servers don't all take the field.
        assertNull(cap(openAiChat.run(openAiChat.pass).second))
    }

    @Test
    fun `the test's config caps output and keeps the effort`() {
        val config = ProviderConfig("x", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6", effort = "high", maxOutputTokens = 64_000)
        val sent = ConnectionTest.configFor(config)
        assertEquals(ConnectionTest.MAX_OUTPUT_TOKENS, sent.maxOutputTokens)
        assertEquals("high", sent.effort)
        assertEquals(256, ConnectionTest.configFor(config.copy(maxOutputTokens = 256)).maxOutputTokens)
        assertFalse(ConnectionTest.request.cache)
    }
}
