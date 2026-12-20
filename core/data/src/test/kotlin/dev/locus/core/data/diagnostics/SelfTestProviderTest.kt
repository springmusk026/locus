package dev.locus.core.data.diagnostics

import dev.locus.core.data.R
import dev.locus.core.data.auth.ConnectionTestResult
import dev.locus.core.linux.EngineText
import dev.locus.core.llm.CheckOutcome
import dev.locus.core.llm.CheckResult
import dev.locus.core.llm.ConnectionCheck
import dev.locus.core.llm.ConnectionProblem
import dev.locus.core.llm.ConnectionReport
import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The self-test's provider check asks Claude on Bedrock and Vertex the server, not Locus's built-in model list. */
class SelfTestProviderTest {
    private val bedrock = ProviderConfig("br", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "anthropic.claude-opus-5-5")
    private val vertex = ProviderConfig("vx", "Vertex", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Vertex("my-project", "global").baseUrl, "claude-opus-4-6")
    private val openAi = ProviderConfig("oa", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-x")

    private fun report(connection: CheckResult) = ConnectionReport(
        listOf(connection) + listOf(ConnectionCheck.STREAMING, ConnectionCheck.USAGE, ConnectionCheck.TOOLS).map { CheckResult(it, CheckOutcome.SKIPPED) },
    )

    private val refused = report(CheckResult(ConnectionCheck.CONNECTION, CheckOutcome.FAIL, ConnectionProblem.WRONG_KEY, 403, "The security token included in the request is invalid."))

    /** A probe whose model list is the built-in one (it answers without the server) and whose test connection gives [tested]. */
    private class Probe(val tested: ConnectionTestResult) {
        val listed = mutableListOf<String>()
        val testedIds = mutableListOf<String>()
        val probe = ProviderProbe(
            problem = { null },
            listModels = { listed += it.id; 6 },
            testConnection = { testedIds += it.id; tested },
            scrub = { it },
        )
    }

    @Test
    fun `a refused Bedrock or Vertex credential fails, though the built-in model list answers`() = runTest {
        listOf(bedrock, vertex).forEach { p ->
            val probe = Probe(ConnectionTestResult.Ran(refused))
            val result = checkProvider(p, probe.probe)
            assertEquals(SelfTestLevel.Fail, result.level, p.name)
            assertEquals(SelfTestFix.OpenModels, result.fix)
            assertEquals(
                EngineText.Res(R.string.data_selftest_provider_refused_message, 403, EngineText.Plain("The security token included in the request is invalid.")),
                result.detail,
            )
            assertEquals(listOf(p.id), probe.testedIds)
            assertTrue(probe.listed.isEmpty(), "the built-in list says nothing about the credential")
        }
    }

    @Test
    fun `a Bedrock provider that answers the test request passes, and one that doesn't answer fails`() = runTest {
        val ok = report(CheckResult(ConnectionCheck.CONNECTION, CheckOutcome.PASS))
        val passed = checkProvider(bedrock, Probe(ConnectionTestResult.Ran(ok)).probe)
        assertEquals(SelfTestLevel.Pass, passed.level)
        assertEquals(EngineText.Res(R.string.data_selftest_provider_answered), passed.detail)

        val missing = report(CheckResult(ConnectionCheck.CONNECTION, CheckOutcome.FAIL, ConnectionProblem.MODEL_NOT_FOUND, 404, "Model not found."))
        val notFound = checkProvider(vertex, Probe(ConnectionTestResult.Ran(missing)).probe)
        // A 404 there is the model or the address, not a server without a model list.
        assertEquals(SelfTestLevel.Fail, notFound.level)

        val down = checkProvider(bedrock, Probe(ConnectionTestResult.Error("Connection refused")).probe)
        assertEquals(SelfTestLevel.Fail, down.level)
        assertEquals(EngineText.Res(R.string.data_selftest_provider_unreachable, bedrock.baseUrl, EngineText.Plain("Connection refused")), down.detail)
    }

    @Test
    fun `an unreachable host with no detail says no answer instead of an empty reason (#699)`() = runTest {
        val unreachable = report(CheckResult(ConnectionCheck.CONNECTION, CheckOutcome.FAIL, ConnectionProblem.UNREACHABLE))
        val result = checkProvider(bedrock, Probe(ConnectionTestResult.Ran(unreachable)).probe)
        assertEquals(SelfTestLevel.Fail, result.level)
        assertEquals(
            EngineText.Res(R.string.data_selftest_provider_unreachable, bedrock.baseUrl, EngineText.Res(R.string.data_selftest_provider_no_answer)),
            result.detail,
        )
    }

    @Test
    fun `a server that answered with a status but no detail is not called no answer`() = runTest {
        val answered = report(CheckResult(ConnectionCheck.CONNECTION, CheckOutcome.FAIL, ConnectionProblem.UNREACHABLE, 502, ""))
        val result = checkProvider(bedrock, Probe(ConnectionTestResult.Ran(answered)).probe)
        assertEquals(SelfTestLevel.Fail, result.level)
        val noAnswer = EngineText.Res(R.string.data_selftest_provider_no_answer)
        assertFalse(noAnswer in mentions(result.detail), "a 502 got an answer: ${result.detail}")
    }

    /** Every text [t] is built from, nested arguments included. */
    private fun mentions(t: EngineText?): List<EngineText> = when (t) {
        null -> emptyList()
        is EngineText.Res -> listOf(t) + t.args.filterIsInstance<EngineText>().flatMap(::mentions)
        else -> listOf(t)
    }

    @Test
    fun `a Bedrock or Vertex server that answered but refused the model or the request says so and points to Models`() = runTest {
        val notFound = report(CheckResult(ConnectionCheck.CONNECTION, CheckOutcome.FAIL, ConnectionProblem.MODEL_NOT_FOUND, 404, "Model access not enabled."))
        val missing = checkProvider(vertex, Probe(ConnectionTestResult.Ran(notFound)).probe)
        assertEquals(SelfTestLevel.Fail, missing.level)
        assertEquals(SelfTestFix.OpenModels, missing.fix)
        assertEquals(EngineText.Res(R.string.data_selftest_provider_request_refused_message, 404, EngineText.Plain("Model access not enabled.")), missing.detail)

        val throttled = report(CheckResult(ConnectionCheck.CONNECTION, CheckOutcome.FAIL, ConnectionProblem.RATE_LIMITED, 429, ""))
        val busy = checkProvider(bedrock, Probe(ConnectionTestResult.Ran(throttled)).probe)
        assertEquals(SelfTestLevel.Fail, busy.level)
        assertEquals(SelfTestFix.OpenModels, busy.fix)
        assertEquals(EngineText.Res(R.string.data_selftest_provider_request_refused, 429), busy.detail)
    }

    @Test
    fun `a report without its connection check doesn't count as a pass`() = runTest {
        val empty = ConnectionReport(listOf(CheckResult(ConnectionCheck.STREAMING, CheckOutcome.PASS)))
        assertEquals(SelfTestLevel.Fail, checkProvider(bedrock, Probe(ConnectionTestResult.Ran(empty)).probe).level)
    }

    @Test
    fun `other providers are still checked with their model list, which spends nothing`() = runTest {
        val probe = Probe(ConnectionTestResult.Ran(refused))
        val result = checkProvider(openAi, probe.probe)
        assertEquals(SelfTestLevel.Pass, result.level)
        assertEquals(EngineText.Plural(R.plurals.data_selftest_provider_listed, 6), result.detail)
        assertEquals(listOf(openAi.id), probe.listed)
        assertTrue(probe.testedIds.isEmpty())
    }
}
