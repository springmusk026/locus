package dev.locus.core.data.diagnostics

import dev.locus.core.data.R
import dev.locus.core.data.auth.ConnectionTestResult
import dev.locus.core.data.auth.ProviderProblem
import dev.locus.core.linux.EngineText
import dev.locus.core.llm.CheckOutcome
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
private suspend fun cloudCheck(p: ProviderConfig, probe: ProviderProbe): SelfTestResult {
    val error = when (val tested = probe.testConnection(p)) {
        is ConnectionTestResult.NotRun -> return SelfTestRules.provider(p, tested.problem.english, null, null, tested.problem.text)
        is ConnectionTestResult.Error -> ProviderError(EngineText.Plain(tested.message), null)
        is ConnectionTestResult.Ran -> tested.report.of(ConnectionCheck.CONNECTION).let { c ->
            when {
                c == null || c.outcome == CheckOutcome.PASS -> null
                c.problem == ConnectionProblem.TIMEOUT -> timeoutError(ConnectionTest.TIMEOUT_MS)
                // A 404 or 405 here is the model or the address, not a server without a model list: no status, so it fails.
                else -> ProviderError(EngineText.Plain(c.detail.orEmpty()), c.status?.takeUnless { it == HTTP_NOT_FOUND || it == HTTP_BAD_METHOD })
            }
        }
    }
    return if (error == null) SelfTestRules.answered(p) else SelfTestRules.provider(p, missing = null, listed = null, error = error)
}

private fun isClaudeCloud(p: ProviderConfig) = p.format == ApiFormat.ANTHROPIC_MESSAGES && AnthropicCloud.parse(p.baseUrl) != null

private const val HTTP_NOT_FOUND = 404
private const val HTTP_BAD_METHOD = 405
private const val MS_PER_SECOND = 1000

private fun timeoutError(timeoutMs: Long) = (timeoutMs / MS_PER_SECOND).toInt().let { ProviderError(EngineText.Plural(R.plurals.data_selftest_provider_timeout, it), null) }
