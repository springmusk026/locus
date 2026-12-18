package dev.locus.core.data.auth

import dev.locus.core.llm.ConnectionErrors
import dev.locus.core.llm.ConnectionReport
import dev.locus.core.llm.ConnectionTest
import kotlinx.coroutines.CancellationException
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig

/** What Settings → Models → Test connection found for a saved provider. */
sealed interface ConnectionTestResult {
    /** The request went out; [report] says how each check went, the provider's messages scrubbed of secrets. */
    data class Ran(val report: ConnectionReport) : ConnectionTestResult

    /** Nothing was sent: [problem] says why (no key, not signed in, an address to confirm, saved keys locked). */
    data class NotRun(val problem: ProviderProblem) : ConnectionTestResult

    /** The test couldn't be set up (the provider's client, its proxy): [message] scrubbed of secrets and shortened. */
    data class Error(val message: String) : ConnectionTestResult
}

/**
 * Test connection for saved provider [config] (docs/design/test-connection.md): one small request with its own saved
 * key only ([ProviderAccess.chatModel] with `primaryKeyOnly`: no backup keys, no key pool, no limit reports; the provider's network
 * settings, scrubbing and Diagnostics as for chats), with the output capped ([ConnectionTest.configFor]). A provider
 * that can't answer yet isn't asked at all. Every text shown is scrubbed of the vault's values and credential patterns
 * before it's shortened, so a cut can't leave half a key the scrub no longer recognises. Not for models on the phone.
 */
suspend fun ProviderAccess.testConnection(config: ProviderConfig): ConnectionTestResult {
    require(config.format != ApiFormat.ON_DEVICE) { "On-device models have no connection to test." }
    problem(config)?.let { return ConnectionTestResult.NotRun(it) }
    // Without backup keys, the key pool or limit reports: the key in the field, and nothing chats share is changed.
    val outcome = runCatching { ConnectionTest.run(chatModel(ConnectionTest.configFor(config), primaryKeyOnly = true)) }
    outcome.exceptionOrNull()?.let { if (it is CancellationException) throw it }
    return outcome.fold(
        onSuccess = { report -> ConnectionTestResult.Ran(report.copy(checks = report.checks.map { c -> c.copy(detail = shown(c.detail)) })) },
        // Set-up failures (the provider's client, its proxy) carry text too: scrubbed like the provider's.
        onFailure = { e -> ConnectionTestResult.Error(shown(e.message ?: e::class.java.simpleName).orEmpty()) },
    )
}

/** [text] as the screen shows it: scrubbed whole first, then shortened. */
private suspend fun ProviderAccess.shown(text: String?): String? = text?.let { ConnectionErrors.short(scrubForDisplay(it)) }
