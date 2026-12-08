package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.QuotaSupport
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.CustomAgent
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** The plan section's rules: what's left, its tone, and which agents show what (docs/design/external-agents.md, "Plan quota"). */
class QuotaUiTest {
    private fun spec(id: String) = AgentCatalog.find(id, emptyList())!!

    @Test
    fun `percent left rounds down, so 100 only when nothing is used`() {
        assertEquals(100, percentLeft(0.0))
        assertEquals(99, percentLeft(0.003))
        assertEquals(12, percentLeft(0.88))
        assertEquals(0, percentLeft(1.0))
        assertEquals(0, percentLeft(1.4))
    }

    @Test
    fun `caution from 80 percent or the vendor's warning, critical at the limit`() {
        assertEquals(Tone.Neutral, quotaTone(QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 0.79)))
        assertEquals(Tone.Caution, quotaTone(QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 0.8)))
        assertEquals(Tone.Caution, quotaTone(QuotaWindow(QuotaWindow.Kind.WEEKLY, warning = true)))
        assertEquals(Tone.Critical, quotaTone(QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 1.0)))
        assertEquals(Tone.Critical, quotaTone(QuotaWindow(QuotaWindow.Kind.FIVE_HOUR, limited = true)))
    }

    @Test
    fun `which agents show what`() {
        val ready = { id: String -> AgentRow(spec(id), AgentPhoneStatus.READY) }
        assertEquals(QuotaSupport.PROBE, assertIs<QuotaView.Known>(quotaView(ready("codex-acp"), null)).support)
        assertEquals(QuotaSupport.AFTER_TURN, assertIs<QuotaView.Known>(quotaView(ready("claude-acp"), AgentQuotaState())).support)
        assertEquals(QuotaView.Terminal, quotaView(ready("antigravity-acp"), null))
        assertEquals(QuotaView.ProviderDependent, quotaView(ready("opencode"), null))
        assertEquals(QuotaView.SignIn, quotaView(AgentRow(spec("kiro"), AgentPhoneStatus.NEEDS_SIGN_IN), null))
        assertNull(quotaView(AgentRow(spec("kiro"), AgentPhoneStatus.NOT_INSTALLED), null))
        assertNull(quotaView(AgentRow(ExternalAgentSpec.custom(CustomAgent("c", "Goose", "goose acp")), AgentPhoneStatus.INSTALLED), null))
        // In a chat over SSH the plan isn't read, whoever the agent is.
        assertEquals(QuotaView.Ssh("mac-mini"), quotaView(spec("codex-acp"), "mac-mini", null))
        assertEquals(QuotaView.Ssh("mac-mini"), quotaView(spec("antigravity-acp"), "mac-mini", null))
    }
}
