package dev.locus.core.data.diagnostics

import dev.locus.core.data.R
import dev.locus.core.data.auth.ConnectionTestResult
import dev.locus.core.data.auth.ProviderProblem
import dev.locus.core.linux.EngineText
import dev.locus.core.llm.CheckOutcome
import dev.locus.core.llm.CheckResult
import dev.locus.core.llm.ConnectionCheck
import dev.locus.core.llm.ConnectionProblem
import dev.locus.core.llm.ConnectionTest
import dev.locus.core.llm.LlmException
import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.withTimeoutOrNull

/** What the self-test's provider check asks of [dev.locus.core.data.auth.ProviderAccess], so its rules run without a network. */
internal class ProviderProbe(
    val problem: suspend (ProviderConfig) -> ProviderProblem?,
    /** How many models the provider lists (its model list request). */
    val listModels: suspend (ProviderConfig) -> Int,
    /** Settings → Models' Test connection ([dev.locus.core.data.auth.testConnection]). */
    val testConnection: suspend (ProviderConfig) -> ConnectionTestResult,
    /** [String] with the vault's values and credential patterns replaced. */
    val scrub: suspend (String) -> String,
)

/** One provider's self-test line ([SelfTest]): nothing is sent for a provider that can't answer anyway. */
internal suspend fun checkProvider(p: ProviderConfig, probe: ProviderProbe, timeoutMs: Long = SelfTest.PROVIDER_TIMEOUT_MS): SelfTestResult {
    // Nothing is sent for a provider that can't answer anyway (no key, not signed in, address to confirm).
    val problem = probe.problem(p)
    return when {
        problem != null -> SelfTestRules.provider(p, missing = problem.english, listed = null, error = null, missingText = problem.text)
        isClaudeCloud(p) -> cloudCheck(p, probe)
        else -> listCheck(p, probe, timeoutMs)
    }
}

/** Any other provider: its model list, which spends nothing and, at most providers, needs the key. */
private suspend fun listCheck(p: ProviderConfig, probe: ProviderProbe, timeoutMs: Long): SelfTestResult {
    val outcome = runCatchingCancellable { withTimeoutOrNull(timeoutMs) { probe.listModels(p) } }
    val error = when (val e = outcome.exceptionOrNull()) {
        null -> if (outcome.getOrNull() == null) timeoutError(timeoutMs) else null
        is LlmException -> ProviderError(EngineText.Plain(probe.scrub(e.message.orEmpty())), e.httpStatus)
        else -> ProviderError(EngineText.Plain(probe.scrub(e.message ?: e::class.java.simpleName)), null)
    }
    return SelfTestRules.provider(p, missing = null, listed = outcome.getOrNull(), error = error)
}

/**
 * Claude on Bedrock or Vertex: their model list is built in ([dev.locus.core.llm.ModelLister]) and answers without the
 * server, so it would pass any credential. Only a request to the model says whether it works: Test connection's one
 * small request, judged by its connection check alone (the address, the credential and the model).
 */
private suspend fun cloudCheck(p: ProviderConfig, probe: ProviderProbe): SelfTestResult = when (val tested = probe.testConnection(p)) {
    is ConnectionTestResult.NotRun -> SelfTestRules.provider(p, tested.problem.english, null, null, tested.problem.text)
    is ConnectionTestResult.Error -> SelfTestRules.provider(p, null, null, ProviderError(EngineText.Plain(tested.message), null))
    is ConnectionTestResult.Ran -> connection(p, tested.report.of(ConnectionCheck.CONNECTION))
}

/** "No answer" when nothing answered ([status] null), else the server's empty reason as before. */
private fun noAnswer(status: Int?): EngineText =
    if (status == null) EngineText.Res(R.string.data_selftest_provider_no_answer) else EngineText.Plain("")

/** What Test connection's connection check [c] says of Claude on Bedrock or Vertex. */
private fun connection(p: ProviderConfig, c: CheckResult?): SelfTestResult {
    val refused = c?.status?.takeIf { it in REQUEST_REFUSED }
    val error = when {
        // A report without its connection check says nothing worked: no answer.
        c == null -> ProviderError(EngineText.Res(R.string.data_selftest_provider_no_answer), null)
        c.outcome == CheckOutcome.PASS -> null
        c.problem == ConnectionProblem.TIMEOUT -> timeoutError(ConnectionTest.TIMEOUT_MS)
        // A host that can't be reached has no detail and no status: say "no answer" rather than an empty reason
        // (#699). A server that answered with a status keeps its own (possibly empty) reason.
        else -> ProviderError(c.detail?.takeIf { it.isNotBlank() || c.status != null }?.let { EngineText.Plain(it) } ?: noAnswer(c.status), c.status)
    }
    return when {
        error == null -> SelfTestRules.answered(p)
        // A 400, 404, 405 or 429 here is the model (access not enabled, a wrong id) or throttling, not a server
        // without a model list or one out of reach.
        refused != null -> requestRefused(p, refused, c?.detail)
        else -> SelfTestRules.provider(p, missing = null, listed = null, error = error)
    }
}

/** The server answered but refused the model or the request ([status], its own words [detail]): fixed in Models. */
private fun requestRefused(p: ProviderConfig, status: Int, detail: String?): SelfTestResult = SelfTestResult(
    SelfTest.providerId(p.id), EngineText.Plain(p.name), SelfTestLevel.Fail,
    detail?.takeIf { it.isNotBlank() }?.let { EngineText.Res(R.string.data_selftest_provider_request_refused_message, status, EngineText.Plain(it)) }
        ?: EngineText.Res(R.string.data_selftest_provider_request_refused, status),
    SelfTestFix.OpenModels,
)

private fun isClaudeCloud(p: ProviderConfig) = p.format == ApiFormat.ANTHROPIC_MESSAGES && AnthropicCloud.parse(p.baseUrl) != null

/** Bad request, not found, method not allowed, too many requests. */
private val REQUEST_REFUSED = setOf(400, 404, 405, 429)
private const val MS_PER_SECOND = 1000

private fun timeoutError(timeoutMs: Long) = (timeoutMs / MS_PER_SECOND).toInt().let { ProviderError(EngineText.Plural(R.plurals.data_selftest_provider_timeout, it), null) }
