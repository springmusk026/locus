package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R

/**
 * The SSH connection dropped during the last turn ([dev.locus.core.data.acp.ExternalChatState.cutOff]): the agent may
 * have done part of it, so the user checks before Send again, which sends the same message as a new one. Never sent
 * by itself (docs/design/external-agents.md, "When the SSH connection drops").
 */
@Composable
internal fun CutOffBanner(header: ExternalChatHeader, actions: ExternalChatActions) {
    Banner(
        stringResource(R.string.external_cut_off_body, header.spec.name),
        Tone.Caution,
        Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        title = stringResource(R.string.external_cut_off_title),
        actionsBelow = true,
    ) {
        ActionRow(contentPadding = PaddingValues()) {
            Button(onClick = actions.cutOff.onSendAgain) { Text(stringResource(R.string.external_cut_off_send_again)) }
            TextButton(onClick = actions.cutOff.onDismiss) { Text(stringResource(R.string.external_cut_off_dismiss)) }
        }
    }
}
