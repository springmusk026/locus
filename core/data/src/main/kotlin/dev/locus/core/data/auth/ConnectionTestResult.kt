package dev.locus.core.data.auth

import dev.locus.core.llm.ConnectionReport
import dev.locus.core.llm.ConnectionTest
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig

/** What Settings → Models → Test connection found for a saved provider. */
sealed interface ConnectionTestResult {
    /** The request went out; [report] says how each check went, the provider's messages scrubbed of secrets. */
    data class Ran(val report: ConnectionReport) : ConnectionTestResult

    /** Nothing was sent: [problem] says why (no key, not signed in, an address to confirm, saved keys locked). */
    data class NotRun(val problem: ProviderProblem) : ConnectionTestResult
}

/**
 * Test connection for saved provider [config] (docs/design/test-connection.md): one small request through the same
 * model chats use ([ProviderAccess.chatModel]: the saved key or sign-in, the provider's network settings, Diagnostics),
 * with the output capped ([ConnectionTest.configFor]). A provider that can't answer yet isn't asked at all. Not for
 * models on the phone, which have nothing to connect to.
 */
suspend fun ProviderAccess.testConnection(config: ProviderConfig): ConnectionTestResult {
    require(config.format != ApiFormat.ON_DEVICE) { "On-device models have no connection to test." }
    problem(config)?.let { return ConnectionTestResult.NotRun(it) }
    val report = ConnectionTest.run(chatModel(ConnectionTest.configFor(config)))
    // The provider's own words are shown on screen: the vault's values and credential patterns come out first.
    return ConnectionTestResult.Ran(report.copy(checks = report.checks.map { c -> c.copy(detail = c.detail?.let { scrubForDisplay(it) }) }))
}
