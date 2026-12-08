package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.AgentQuotas
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.QuotaSupport

private const val OPENCODE = "opencode"

/** What an agent's plan section shows (docs/design/external-agents.md, "Plan quota"). */
internal sealed interface QuotaView {
    /** Read from the vendor's tool, or told after turns: whatever is known ([state]) and how ([support]). */
    data class Known(val support: QuotaSupport, val state: AgentQuotaState) : QuotaView

    /** Antigravity: only the user asks, in the terminal. */
    data object Terminal : QuotaView

    /** OpenCode: its plan is its provider's. */
    data object ProviderDependent : QuotaView

    /** The agent isn't signed in on the phone. */
    data object SignIn : QuotaView

    /** The chat runs on [host] over SSH: its sign-in may be another account's, so the plan isn't read. */
    data class Ssh(val host: String) : QuotaView
}

/** The plan section for an agent on the Agents screen; null when there's nothing to say (not on the phone, custom agents). */
internal fun quotaView(row: AgentRow, state: AgentQuotaState?): QuotaView? {
    val support = AgentQuotas.support(row.spec.id)
    return when {
        row.spec.custom || !phoneReady(row) -> null
        row.spec.id == OPENCODE -> QuotaView.ProviderDependent
        support == QuotaSupport.NONE -> null
        row.status == AgentPhoneStatus.NEEDS_SIGN_IN -> QuotaView.SignIn
        support == QuotaSupport.TERMINAL -> QuotaView.Terminal
        else -> QuotaView.Known(support, state ?: AgentQuotaState())
    }
}

/** The plan section in a chat: on the phone as on the Agents screen; over SSH, not read. */
internal fun quotaView(spec: ExternalAgentSpec, sshHost: String?, state: AgentQuotaState?): QuotaView? {
    val support = AgentQuotas.support(spec.id)
    return when {
        spec.custom -> null
        spec.id == OPENCODE -> QuotaView.ProviderDependent
        support == QuotaSupport.NONE -> null
        sshHost != null -> QuotaView.Ssh(sshHost)
        support == QuotaSupport.TERMINAL -> QuotaView.Terminal
        else -> QuotaView.Known(support, state ?: AgentQuotaState())
    }
}

