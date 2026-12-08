package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentQuota
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalUsage
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.QuotaProblem
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** Plan quota (docs/design/external-agents.md, "Plan quota"): the Agents rows, an agent's sheet, and the chat's usage sheet, in each state. */
class QuotaScreenshots : ScreenshotTest() {
    private val two = listOf(Variant.Light360, Variant.Dark360)
    private val now = 1_796_700_000_000L
    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun spec(id: String) = AgentCatalog.find(id, emptyList())!!

    private val codexQuota = AgentQuota(
        listOf(
            QuotaWindow(QuotaWindow.Kind.FIVE_HOUR, used = 0.34, resetsAt = now + 3 * hour),
            QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 0.88, resetsAt = now + 4 * day),
            QuotaWindow(QuotaWindow.Kind.CREDITS, balance = "12.50"),
        ),
        "Plus", now - 60_000, AgentQuota.Source.CODEX_APP_SERVER,
    )
    private val claudeQuota = AgentQuota(
        listOf(
            QuotaWindow(QuotaWindow.Kind.FIVE_HOUR, used = 0.41, resetsAt = now + 2 * hour),
            QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 0.12, resetsAt = now + 5 * day),
        ),
        null, now - 25 * 60_000, AgentQuota.Source.CLAUDE_TURN,
    )
    private val kiroQuota = AgentQuota(
        listOf(QuotaWindow(QuotaWindow.Kind.MONTHLY, used = 1.0, resetsAt = now + 23 * day, usedAmount = 50.0, limitAmount = 50.0, limited = true)),
        "Kiro Free", now - 2 * 60_000, AgentQuota.Source.KIRO,
    )
    private val copilotQuota = AgentQuota(
        listOf(QuotaWindow(QuotaWindow.Kind.PREMIUM_REQUESTS, used = 0.005, resetsAt = now + 23 * day, usedAmount = 1.0, limitAmount = 200.0)),
        null, now - 3 * hour, AgentQuota.Source.COPILOT,
    )

    private val state = AgentsUiState(
        agents = listOf(
            AgentRow(spec("claude-acp"), AgentPhoneStatus.READY),
            AgentRow(spec("codex-acp"), AgentPhoneStatus.READY),
            AgentRow(spec("opencode"), AgentPhoneStatus.INSTALLED),
            AgentRow(spec("kiro"), AgentPhoneStatus.READY),
            AgentRow(spec("github-copilot-cli"), AgentPhoneStatus.READY),
            AgentRow(spec("antigravity-acp"), AgentPhoneStatus.READY),
        ),
        quotas = mapOf(
            "claude-acp" to AgentQuotaState(claudeQuota, checkedAt = now),
            "codex-acp" to AgentQuotaState(codexQuota, checkedAt = now),
            "kiro" to AgentQuotaState(kiroQuota, checkedAt = now),
            "github-copilot-cli" to AgentQuotaState(copilotQuota, problem = QuotaProblem.OFFLINE, checkedAt = now),
        ),
        loaded = true,
    )

    @Test
    fun rows() = snap("quota-agents-list", heightDp = 1100, variants = two + Variant.Font200) {
        AgentsScreen(state, null, null, AgentsActions(), now = now)
    }

    @Test
    fun rowsCheckingAndUnavailable() = snap("quota-agents-list-checking", heightDp = 900, variants = two) {
        AgentsScreen(
            state.copy(
                quotas = mapOf(
                    "codex-acp" to AgentQuotaState(checking = true),
                    "kiro" to AgentQuotaState(problem = QuotaProblem.UNREADABLE, checkedAt = now),
                ),
            ),
            null, null, AgentsActions(), now = now,
        )
    }

    @Test
    fun codexSheet() = snap("quota-sheet-codex", heightDp = 1800, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "details:codex-acp", now = now)
    }

    @Test
    fun copilotStaleOffline() = snap("quota-sheet-copilot-offline", heightDp = 1700, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "details:github-copilot-cli", now = now)
    }

    @Test
    fun kiroLimitReached() = snap("quota-sheet-kiro-limit", heightDp = 1700, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "details:kiro", now = now)
    }

    @Test
    fun kiroUnreadableChecking() = snap("quota-sheet-kiro-unreadable", heightDp = 1700, variants = two) {
        AgentsScreen(
            state.copy(quotas = mapOf("kiro" to AgentQuotaState(problem = QuotaProblem.UNREADABLE, checkedAt = now))),
            null, null, AgentsActions(), initialSheet = "details:kiro", now = now,
        )
    }

    @Test
    fun codexChecking() = snap("quota-sheet-codex-checking", heightDp = 1800, variants = two) {
        AgentsScreen(state.copy(quotas = mapOf("codex-acp" to AgentQuotaState(checking = true))), null, null, AgentsActions(), initialSheet = "details:codex-acp", now = now)
    }

    @Test
    fun codexSignedOut() = snap("quota-sheet-codex-signed-out", heightDp = 1800, variants = two) {
        AgentsScreen(
            state.copy(agents = state.agents.map { if (it.spec.id == "codex-acp") it.copy(status = AgentPhoneStatus.NEEDS_SIGN_IN) else it }),
            null, null, AgentsActions(), initialSheet = "details:codex-acp", now = now,
        )
    }

    @Test
    fun antigravityTerminal() = snap("quota-sheet-antigravity", heightDp = 1500, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "details:antigravity-acp", now = now)
    }

    @Test
    fun claudeBeforeAnyTurn() = snap("quota-sheet-claude-none", heightDp = 1600, variants = two) {
        AgentsScreen(state.copy(quotas = emptyMap()), null, null, AgentsActions(), initialSheet = "details:claude-acp", now = now)
    }

    @Test
    fun opencode() = snap("quota-sheet-opencode", heightDp = 1500, variants = two) {
        AgentsScreen(state, null, null, AgentsActions(), initialSheet = "details:opencode", now = now)
    }

    // ---- The chat's usage sheet ----

    private val usage = ExternalUsage(used = 53_000, size = 200_000, cost = 0.42, currency = "USD")

    @Test
    fun usageWithPlan() = snap("quota-usage-claude", heightDp = 1200, variants = two + Variant.Font200) {
        UsageSheet("Claude", usage, onDismiss = {}, plan = UsagePlan(QuotaView.Known(QuotaSupport.AFTER_TURN, AgentQuotaState(claudeQuota)), now))
    }

    @Test
    fun usagePlanOnlyKiroCredits() = snap("quota-usage-kiro", heightDp = 1000, variants = two) {
        UsageSheet("Kiro CLI", null, onDismiss = {}, plan = UsagePlan(QuotaView.Known(QuotaSupport.PROBE, AgentQuotaState(kiroQuota, checkedAt = now)), now, chatCredits = 1.37))
    }

    @Test
    fun usageCodexFromSessionFile() = snap("quota-usage-codex-file", heightDp = 1100, variants = two) {
        val file = codexQuota.copy(asOf = now - 50 * 60_000, source = AgentQuota.Source.CODEX_SESSION_FILE)
        UsageSheet("Codex", null, onDismiss = {}, plan = UsagePlan(QuotaView.Known(QuotaSupport.PROBE, AgentQuotaState(file, problem = QuotaProblem.OFFLINE, checkedAt = now)), now))
    }

    @Test
    fun usageOverSsh() = snap("quota-usage-ssh", heightDp = 900, variants = two) {
        UsageSheet("Codex", usage, onDismiss = {}, plan = UsagePlan(QuotaView.Ssh("mac-mini"), now))
    }

    @Test
    fun chatHeaderPlanButton() = snap("quota-chat-header", variants = two) {
        val header = ExternalChatHeader("Fix the login", spec("github-copilot-cli"), ExternalWhere.Phone("projects/garden-app"))
        ExternalChatScreen(
            header = header,
            found = true,
            state = ExternalChatState(phase = ExternalPhase.Ready, transcript = ExternalTranscript()),
            changed = emptyMap(),
            install = null,
            actions = ExternalChatActions(),
            quota = AgentQuotaState(copilotQuota, checkedAt = now),
            now = now,
        )
    }
}
