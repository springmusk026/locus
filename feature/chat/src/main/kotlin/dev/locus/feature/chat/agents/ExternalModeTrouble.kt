package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AcpConfigOption
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.ModeTrouble
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R

/**
 * The agent lacks the mode that works on the phone ([dev.locus.core.data.acp.PhoneModes]), so its commands fail: Update
 * installs Locus's version over it, and the chat starts it again (docs/design/external-agents.md, "Codex on the phone").
 */
@Composable
internal fun ModeTroubleBanner(header: ExternalChatHeader, trouble: ModeTrouble, actions: ExternalChatActions) {
    val name = header.spec.name
    val outdated = trouble == ModeTrouble.OUTDATED
    Banner(
        stringResource(if (outdated) R.string.external_modes_outdated_body else R.string.external_modes_not_allowed_body, name),
        Tone.Caution,
        Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        title = stringResource(if (outdated) R.string.external_modes_outdated_title else R.string.external_modes_not_allowed_title, name),
        actionsBelow = true,
    ) {
        if (outdated) {
            ActionRow(contentPadding = PaddingValues()) {
                Button(onClick = actions.onInstall) { Text(stringResource(R.string.external_modes_update)) }
            }
        }
    }
}

/** Under a command that failed because the agent's own sandbox can't start on the phone: why, in plain words; null where that isn't so. */
@Composable
internal fun sandboxNote(header: ExternalChatHeader?, state: ExternalChatState): String? {
    if (header == null || !header.limitedModes) return null
    return stringResource(if (state.modeTrouble == ModeTrouble.OUTDATED) R.string.external_tool_sandbox_update else R.string.external_tool_sandbox, header.spec.name)
}

/** Under the agent's modes on the phone: why some aren't there, and what protects the user in the one that is. */
@Composable
internal fun modesNote(header: ExternalChatHeader, state: ExternalChatState, option: AcpConfigOption): String? {
    if (!header.limitedModes || option.category != AcpConfigOption.MODE) return null
    val words = when (state.modeTrouble) {
        null -> R.string.external_modes_note
        ModeTrouble.OUTDATED -> R.string.external_modes_outdated_body
        ModeTrouble.NOT_ALLOWED -> R.string.external_modes_not_allowed_body
    }
    return stringResource(words, header.spec.name)
}

/** Some of the agent's modes don't work where this chat runs. */
private val ExternalChatHeader.limitedModes: Boolean get() = where is ExternalWhere.Phone && spec.phoneModes != null
