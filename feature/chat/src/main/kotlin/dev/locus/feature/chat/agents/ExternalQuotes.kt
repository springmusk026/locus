package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem

/**
 * Whether the agent's replies offer Quote and Quote reply (docs/design/quote-reply.md): while the box takes text, as
 * the composer's own check says, not while signing in nor with an agent of another protocol version.
 */
internal val ExternalChatState.quotable: Boolean
    get() = phase.let { p -> p !is ExternalPhase.SignIn && !(p is ExternalPhase.Offline && p.problem is ExternalProblem.Version) }
