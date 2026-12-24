package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals

/** Which of an agent's errors are about a limit (docs/design/usage-limits.md, "Coding agents' limit errors"). */
class AgentLimitErrorsTest {
    private fun limit(code: Int, message: String, data: String? = null) =
        AgentLimitErrors.isLimit(AcpException(code, message, data?.let { AcpConnection.JSON.parseToJsonElement(it) }))

    /** Each as its agent's source writes it, at the version Locus installs where it's open source. */
    private val limits = listOf(
        // OpenCode v2.5.1: packages/core/src/session/to-session-error.ts and packages/cli/src/acp/error.ts.
        Triple(-32603, "Internal error: Free usage limit reached. Connect a provider or subscribe to OpenCode Go to keep going, or switch models.", """{"service":"session","errorName":"provider.free-limit"}"""),
        Triple(-32603, "Internal error: Too many requests", """{"service":"session","errorName":"provider.rate-limit","status":429}"""),
        Triple(-32603, "Internal error: You've reached the spend limit for this model. Switch models to keep going.", """{"service":"session","errorName":"provider.model-budget-limit"}"""),
        // Its kind alone is enough, whatever the words.
        Triple(-32603, "Internal error: Limit", """{"errorName":"provider.chatgpt-limit"}"""),
        // claude-agent-acp v0.118.1: src/result-end.ts (errorKind), src/quota-status.ts (-32003).
        Triple(-32003, "You've hit your limit \u00b7 resets 3pm", null),
        Triple(-32603, "Internal error: API Error", """{"errorKind":"rate_limit"}"""),
        Triple(-32603, "Internal error: Something", """{"errorKind":"billing_error"}"""),
        // codex-acp 2.17.0: src/AccountQuota.ts, src/CodexEventHandler.ts.
        Triple(-32003, "Try again later.", null),
        Triple(-32603, "Internal error", """{"message":"Codex turn failed.","codexErrorInfo":"usageLimitExceeded"}"""),
        // Gemini CLI: packages/cli/src/acp/acpSession.ts.
        Triple(429, "Rate limit exceeded. Try again later.", null),
        // Kiro (github.com/kirodotdev/Kiro issues 12313 and 11201) and Copilot (github.com/github/copilot-cli issue 730): words only.
        Triple(-32603, "You've reached your monthly usage limit. Please return next month to continue building.", null),
        Triple(-32603, "Monthly request limit reached - The limits reset on 01/01.", null),
        Triple(-32603, "The request was throttled by the service", null),
        Triple(-32603, "Quota exceeded. Upgrade to increase your limit", null),
        Triple(-32603, "402 You have no quota", null),
    )

    private val others = listOf(
        Triple(-32000, "Your User ID is temporarily suspended. We detected unusual user activity.", """{"errorType":"TemporarilySuspendedError"}"""),
        Triple(-32603, "Internal error: Overloaded", """{"errorKind":"overloaded"}"""),
        Triple(-32603, "Internal error: prompt is too long: 210000 tokens > 200000 maximum", """{"errorKind":"invalid_request"}"""),
        Triple(-32603, "The context window limit was reached", """{"codexErrorInfo":"contextWindowExceeded"}"""),
        Triple(-32603, "Token limit exceeded for this conversation", null),
        Triple(-32603, "write EDQUOT: disk quota exceeded", null),
        Triple(-32603, "Internal error", """{"codexErrorInfo":{"httpConnectionFailed":{"httpStatusCode":503}},"status":500}"""),
        Triple(-32603, "Internal error", """{"errorName":null}"""),
        Triple(-32603, "", null),
    )

    @Test
    fun `quotas, spending limits and rate limits are limits, whether stated or only said`() {
        assertEquals(emptyList(), limits.filterNot { (code, message, data) -> limit(code, message, data) })
    }

    @Test
    fun `a suspended account, an overload, a full context or disk aren't`() {
        assertEquals(emptyList(), others.filter { (code, message, data) -> limit(code, message, data) })
    }
}
