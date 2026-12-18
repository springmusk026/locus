package dev.locus.core.llm

import dev.locus.core.llm.CheckOutcome.FAIL
import dev.locus.core.llm.CheckOutcome.PASS
import dev.locus.core.llm.CheckOutcome.SKIPPED
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.TokenUsage
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** How a connection test reads failures that aren't one adapter's: time, the network, cut-off streams, odd replies. */
class ConnectionVerdictTest {
    private class Scripted(private val body: suspend kotlinx.coroutines.flow.FlowCollector<ChatEvent>.() -> Unit) : ChatModel {
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow(body)
    }

    private fun turn(calls: List<Part.ToolCall> = emptyList(), stop: StopReason = StopReason.TOOL_USE, usage: TokenUsage? = TokenUsage(10, 2)) =
        AssistantTurn("", calls, stop, ApiFormat.OPENAI_CHAT, null, usage = usage)

    private val ping = Part.ToolCall("c1", ConnectionTest.TOOL_NAME, """{"echo":"ok"}""")

    private fun ConnectionReport.outcomes() = checks.map { it.outcome }

    @Test
    fun `nothing answering in time is a timeout at the connection, and a stalled stream one at streaming`() = runTest {
        val silent = ConnectionTest.run(Scripted { awaitCancellation() }, timeoutMs = 1_000)
        assertEquals(listOf(FAIL, SKIPPED, SKIPPED, SKIPPED), silent.outcomes())
        assertEquals(ConnectionProblem.TIMEOUT, silent.checks[0].problem)

        val stalled = ConnectionTest.run(Scripted { emit(ChatEvent.TextDelta("o")); awaitCancellation() }, timeoutMs = 1_000)
        assertEquals(listOf(PASS, FAIL, SKIPPED, SKIPPED), stalled.outcomes())
        assertEquals(ConnectionProblem.TIMEOUT, stalled.checks[1].problem)
    }

    @Test
    fun `an unknown host is unreachable, and a connection dropped mid-reply a cut-off stream`() = runTest {
        val dns = ConnectionTest.run(Scripted { throw java.net.UnknownHostException("res.openai.azure.com") })
        assertEquals(ConnectionProblem.UNREACHABLE, dns.checks[0].problem)
        assertEquals(listOf(FAIL, SKIPPED, SKIPPED, SKIPPED), dns.outcomes())

        val dropped = ConnectionTest.run(Scripted { emit(ChatEvent.TextDelta("o")); throw StreamIdleException(60_000) })
        assertEquals(listOf(PASS, FAIL, SKIPPED, SKIPPED), dropped.outcomes())
        assertEquals(ConnectionProblem.CUT_OFF, dropped.checks[1].problem)
    }

    @Test
    fun `a body that isn't a stream fails streaming`() = kotlinx.coroutines.runBlocking<Unit> {
        // A 200 with a JSON reply: the adapter finds no events and no end.
        val engine = RecordingEngine(HttpStatusCode.OK, """{"choices":[{"message":{"content":"ok"}}]}""")
        val config = ProviderConfig("p", "Custom", ApiFormat.OPENAI_CHAT, "https://llm.example.com/v1", "m")
        val report = ConnectionTest.run(OpenAiChatModel(engine.client, config, "fake-key"))
        assertEquals(listOf(PASS, FAIL, SKIPPED, SKIPPED), report.outcomes())
        assertEquals(ConnectionProblem.NOT_STREAMED, report.checks[1].problem)

        val cut = ConnectionTest.run(Scripted { emit(ChatEvent.TextDelta("o")); throw streamCutOff("Custom", "[DONE]") })
        assertEquals(ConnectionProblem.CUT_OFF, cut.checks[1].problem)
    }

    @Test
    fun `quota, rate limits, a wrong path and other refusals are told apart`() = runTest {
        suspend fun problem(status: Int, body: String): CheckResult =
            ConnectionTest.run(Scripted { throw httpError("P", status, body) }).checks[0]
        assertEquals(ConnectionProblem.QUOTA, problem(429, """{"error":{"type":"insufficient_quota","message":"You exceeded your current quota"}}""").problem)
        assertEquals(ConnectionProblem.RATE_LIMITED, problem(429, """{"error":{"message":"Rate limit reached"}}""").problem)
        assertEquals(ConnectionProblem.WRONG_URL, problem(404, """{"error":{"code":"404","message":"Resource not found"}}""").problem)
        assertEquals(ConnectionProblem.WRONG_URL, problem(404, "<html>Not Found</html>").problem)
        val other = problem(500, """{"error":{"message":"The server had an error"}}""")
        assertEquals(ConnectionProblem.OTHER, other.problem)
        assertEquals(500, other.status)
        assertTrue(other.detail!!.contains("server had an error"), other.detail)
        // Ollama's missing model, and OpenRouter's unknown id.
        assertEquals(ConnectionProblem.MODEL_NOT_FOUND, problem(404, """{"error":"model \"llama9\" not found, try pulling it first"}""").problem)
        assertEquals(ConnectionProblem.MODEL_NOT_FOUND, problem(400, """{"error":{"message":"nope/x is not a valid model ID","code":400}}""").problem)
        // OpenRouter's 404 for a model without tool support is about the tools.
        assertEquals(ConnectionProblem.TOOLS_UNSUPPORTED, ConnectionTest.run(Scripted { throw httpError("P", 404, """{"error":{"message":"No endpoints found that support tool use."}}""") }).checks[3].problem)
        // Gemini's own key refusal is a 400.
        val gemini = GeminiErrors.http("Gemini", 400, """{"error":{"code":400,"message":"API key not valid.","status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}""")
        assertEquals(ConnectionProblem.WRONG_KEY, ConnectionTest.run(Scripted { throw gemini }).checks[0].problem)
    }

    @Test
    fun `a 403 shows its status and message instead of blaming the key, and a 401 is the key`() = runTest {
        val denied = httpError("Azure OpenAI", 403, """{"error":{"code":"AuthenticationTypeDisabled","message":"Public access is disabled. Please configure private endpoint."}}""")
        assertEquals(LlmFailure.AUTH, denied.kind)
        val check = ConnectionTest.run(Scripted { throw denied }).checks[0]
        assertEquals(ConnectionProblem.OTHER, check.problem)
        assertEquals(403, check.status)
        assertTrue(check.detail!!.contains("Public access is disabled"), check.detail)
        assertEquals(ConnectionProblem.WRONG_KEY, ConnectionTest.run(Scripted { throw httpError("Azure OpenAI", 401, """{"error":{"code":"401","message":"Access denied"}}""") }).checks[0].problem)
    }

    @Test
    fun `the detail is kept whole for the caller to scrub, and short cuts it afterwards`() = runTest {
        val long = "y".repeat(400)
        val check = ConnectionTest.run(Scripted { throw httpError("P", 500, """{"error":{"message":"$long"}}""") }).checks[0]
        assertTrue(check.detail!!.length >= 400, "not cut before scrubbing")
        assertEquals(201, ConnectionErrors.short(check.detail)!!.length)
    }

    @Test
    fun `tool call problems are told apart`() = runTest {
        suspend fun tools(t: AssistantTurn) = ConnectionTest.run(Scripted { emit(ChatEvent.Completed(t)) }).of(ConnectionCheck.TOOLS)!!
        assertEquals(PASS, tools(turn(listOf(ping))).outcome)
        assertEquals(PASS, tools(turn(listOf(ping.copy(argumentsJson = "")))).outcome)
        assertEquals(ConnectionProblem.TOOL_ARGS_INVALID, tools(turn(listOf(ping.copy(argumentsJson = "{\"echo\":")))).problem)
        assertEquals(ConnectionProblem.TOOL_NOT_CALLED, tools(turn(listOf(ping.copy(name = "pong")), StopReason.END_TURN)).problem)
        assertEquals(ConnectionProblem.OUT_OF_TOKENS, tools(turn(stop = StopReason.MAX_TOKENS)).problem)
    }

    @Test
    fun `usage counts cached input, and a stream that ends without a turn fails streaming`() = runTest {
        val cached = ConnectionTest.run(Scripted { emit(ChatEvent.Completed(turn(listOf(ping), usage = TokenUsage(0, 3, cacheRead = 40)))) })
        assertEquals(PASS, cached.of(ConnectionCheck.USAGE)!!.outcome)
        val zero = ConnectionTest.run(Scripted { emit(ChatEvent.Completed(turn(listOf(ping), usage = TokenUsage(0, 0)))) })
        assertEquals(ConnectionProblem.NO_USAGE, zero.of(ConnectionCheck.USAGE)!!.problem)
        val none = ConnectionTest.run(Scripted { emit(ChatEvent.TextDelta("ok")) })
        assertEquals(listOf(PASS, FAIL, SKIPPED, SKIPPED), none.outcomes())
    }

    @Test
    fun `cancellation is rethrown, not reported`() = runTest {
        assertFailsWith<CancellationException> { ConnectionTest.run(Scripted { throw CancellationException("closed") }) }
    }
}
