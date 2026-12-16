package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.LocusIcons
import dev.locus.feature.chat.R

/**
 * The body of a chat opened from the agent's earlier sessions before their messages have come
 * (docs/design/external-agents.md, "Reopening a chat"): loading them while the agent starts and replays them, or, when
 * the agent isn't running (a problem or a sign-in, explained with its action in the dock), when they'll come.
 */
@Composable
internal fun EarlierMessages(header: ExternalChatHeader, state: ExternalChatState, modifier: Modifier = Modifier) {
    val phase = state.phase
    val loading = phase is ExternalPhase.Connecting || (phase is ExternalPhase.Offline && phase.problem == null)
    if (loading) {
        EmptyState(
            stringResource(R.string.external_earlier_loading_title),
            stringResource(R.string.external_earlier_loading_body, header.spec.name),
            modifier,
            action = { InlineSpinner() },
        )
    } else {
        EmptyState(
            stringResource(R.string.external_earlier_waiting_title),
            stringResource(R.string.external_earlier_waiting_body, header.spec.name),
            modifier,
            icon = LocusIcons.Chats,
        )
    }
}
