package dev.locus.feature.onboarding

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.designsystem.IconShape
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.entrance
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.model.SettingsDestination

/** The end of setup: ready when it is, and otherwise the one thing left. The mark is setup's one moment; it plays once. */
@Composable
internal fun ColumnScope.DoneStep(state: OnboardingUiState, viewModel: OnboardingViewModel, onOpenWorkspace: () -> Unit) {
    val outcome = modelOutcome(state, viewModel)
    val agentName = viewModel.answers.agentName.trim().ifBlank { AgentHome.DEFAULT_NAME }
    if (outcome.blocks) {
        StepHeading(stringResource(R.string.onboarding_done_almost), stringResource(R.string.onboarding_done_body))
        ModelSurface(outcome, state.defaultProvider, modelNote(outcome, viewModel), viewModel::testModel, onChange = { viewModel.changeKey(state.defaultProvider) })
    } else {
        ShapedIcon(LocusIcons.Sparkle, Modifier.padding(start = Spacing.sm, top = Spacing.sm).entrance(0), Tone.Brand, IconShape.Sunny, IconSize.hero)
        StepHeading(stringResource(R.string.onboarding_done_title, agentName), stringResource(R.string.onboarding_done_body), Modifier.entrance(1))
    }
    JoinedList(Modifier.entrance(2)) {
        if (!outcome.blocks) piece { ModelRow(state.defaultProvider?.let { modelLine(it) }.orEmpty(), connected = outcome == ModelOutcome.Connected, onCheck = { viewModel.go(Step.Test) }) }
        piece {
            Summary(LocusIcons.Note, stringResource(R.string.onboarding_done_agent), stringResource(R.string.onboarding_done_agent_value, agentName, stringResource(viewModel.answers.style.labelRes).lowercase()))
        }
        piece { Summary(LocusIcons.Shield, stringResource(R.string.onboarding_done_approvals), stringResource(viewModel.shownProfile?.titleRes ?: R.string.onboarding_profile_keep_title)) }
        piece {
            val installed = state.linux == LinuxStatus.Ready
            Summary(
                LocusIcons.Terminal, stringResource(R.string.onboarding_done_linux), if (installed) stringResource(R.string.onboarding_done_linux_installed) else null,
                stringResource(R.string.onboarding_done_linux_missing), onOpen = onOpenWorkspace,
            )
        }
        piece { Summary(LocusIcons.Server, stringResource(R.string.onboarding_done_machines), state.sshHosts.joinToString { it.alias }.ifEmpty { null }, onOpen = pageOpener(SettingsDestination.Ssh)) }
        piece {
            Summary(
                LocusIcons.Plug, stringResource(R.string.onboarding_done_integrations), state.integrations.filter { it.second }.joinToString { it.first.name }.ifEmpty { null },
                onOpen = pageOpener(SettingsDestination.Integrations),
            )
        }
    }
    val imported by viewModel.importedChats.collectAsStateWithLifecycle()
    ImportRow(imported)
}

@Composable
private fun ModelRow(line: String, connected: Boolean, onCheck: () -> Unit) {
    val title = stringResource(R.string.onboarding_done_model)
    if (connected) Summary(LocusIcons.Sparkle, title, line)
    // Nothing has proved it works yet, so there's no tick: the row leads to the check.
    else Summary(LocusIcons.Sparkle, title, null, stringResource(R.string.onboarding_done_model_unchecked, line), onOpen = onCheck)
}

@Composable
private fun pageOpener(page: SettingsDestination): (() -> Unit)? = Locus.settings?.let { settings -> { settings.open(page) } }

/**
 * What one step came to. Something not set up opens the place that sets it up ([onOpen]: a Settings page, the Workspace);
 * back returns to this step.
 */
@Composable
private fun Summary(icon: ImageVector, title: String, value: String?, fallback: String = stringResource(R.string.onboarding_done_none), onOpen: (() -> Unit)? = null) {
    val open = onOpen.takeIf { value == null }
    ListRow(
        title,
        subtitle = value ?: fallback,
        titleMaxLines = 2,
        subtitleMaxLines = 3,
        onClick = open,
        leading = { ShapedIcon(icon) },
        trailing = {
            if (value != null) Icon(LocusIcons.Check, contentDescription = stringResource(R.string.onboarding_done_checked), Modifier.size(IconSize.medium), tint = Locus.colors.live)
            else if (open != null) RowChevron()
        },
        strong = true,
    )
}

/**
 * Coming from ChatGPT or Claude: the import is one tap away (docs/design/import-chats.md). It opens Settings →
 * Backup & restore → Import from ChatGPT or Claude; back returns here.
 */
@Composable
private fun ImportRow(imported: Int) {
    val open = pageOpener(SettingsDestination.ImportChats)
    JoinedList(color = MaterialTheme.colorScheme.secondaryContainer) {
        piece {
            ListRow(
                stringResource(R.string.onboarding_done_import_title),
                subtitle = if (imported > 0) pluralStringResource(R.plurals.onboarding_done_import_done, imported, imported) else stringResource(R.string.onboarding_done_import_body),
                titleMaxLines = 3,
                subtitleMaxLines = Int.MAX_VALUE,
                onClick = open,
                leading = { Icon(LocusIcons.Chats, contentDescription = null) },
                trailing = if (open != null) ({ RowChevron() }) else null,
            )
        }
    }
}
