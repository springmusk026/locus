package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.CustomAgent
import dev.locus.feature.chat.R

/** Shown once, before the first external chat: the agent's own tools run outside Locus's checks. */
@Composable
internal fun ExplainSheet(spec: ExternalAgentSpec, onDismiss: () -> Unit, onContinue: () -> Unit) {
    LocusSheet(
        title = stringResource(R.string.agents_explain_title),
        onDismiss = onDismiss,
        action = stringResource(R.string.agents_explain_continue),
        onAction = onContinue,
    ) {
        ExplainRow(LocusIcons.Shield, stringResource(R.string.agents_explain_tools, spec.name))
        ExplainRow(LocusIcons.Check, stringResource(R.string.agents_explain_shown))
        ExplainRow(LocusIcons.Key, stringResource(R.string.agents_explain_keys, spec.name))
        ExplainRow(LocusIcons.Stop, stringResource(R.string.agents_explain_stop))
    }
}

@Composable
private fun ExplainRow(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
        IconTile(icon)
        Text(text, Modifier.weight(1f).padding(top = Spacing.xs), style = LocusType.rowSupporting)
    }
}

/** Add or change a custom agent: a name and the command that starts it in ACP mode. */
@Composable
internal fun CustomAgentSheet(existing: ExternalAgentSpec?, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(existing?.name.orEmpty()) }
    var command by rememberSaveable { mutableStateOf(existing?.command.orEmpty()) }
    val valid = CustomAgent.cleanName(name) != null && CustomAgent.cleanCommand(command) != null
    LocusSheet(
        title = stringResource(if (existing == null) R.string.agents_custom_add_title else R.string.agents_custom_edit_title),
        subtitle = stringResource(R.string.agents_custom_subtitle),
        onDismiss = onDismiss,
        action = stringResource(R.string.agents_save),
        actionEnabled = valid,
        onAction = { onSave(name, command) },
    ) {
        ProseField(
            name, { name = it.take(CustomAgent.MAX_NAME) },
            label = stringResource(R.string.agents_custom_name), singleLine = true,
        )
        OutlinedTextField(
            command, { command = it.take(CustomAgent.MAX_COMMAND) }, Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.agents_custom_command_label)) },
            placeholder = { Text(stringResource(R.string.agents_custom_command_hint)) },
            textStyle = LocusType.code,
            singleLine = true,
        )
        SupportingText(stringResource(R.string.agents_custom_note), style = LocusType.rowSupporting)
    }
}
