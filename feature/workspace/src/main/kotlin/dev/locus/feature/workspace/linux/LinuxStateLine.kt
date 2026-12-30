package dev.locus.feature.workspace.linux

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.linux.LinuxOperation
import dev.locus.core.data.linux.LinuxPanel
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.fill
import dev.locus.feature.workspace.R

/** How Linux is, in one line of words, and the tone it colours the row with: Caution and Critical only while the person is needed. */
internal data class LinuxStateLine(val text: String, val tone: Tone)

/** Whether there's a Linux to open a terminal in: also while it's repaired, updated or given a package. */
internal val LinuxPanel.isInstalled: Boolean
    get() = this is LinuxPanel.Installed || (this is LinuxPanel.Working && operation != LinuxOperation.Install && operation != LinuxOperation.Remove)

/** [state] in words for Workspace's Linux row (docs/design/linux-setup.md, "Workspace → Linux"). */
@Composable
internal fun linuxStateLine(state: LinuxUiState): LinuxStateLine = when (val panel = state.panel) {
    is LinuxPanel.Unavailable -> LinuxStateLine(stringResource(R.string.workspace_linux_chip_unavailable), Tone.Neutral)
    is LinuxPanel.NotInstalled -> LinuxStateLine(stringResource(R.string.workspace_linux_row_offer), Tone.Neutral)
    is LinuxPanel.Working -> LinuxStateLine(stringResource(R.string.workspace_files_row_meta, workingLabel(panel.operation), panel.step.asString()), Tone.Brand)
    is LinuxPanel.Failed -> LinuxStateLine(stringResource(R.string.workspace_linux_failed_title), Tone.Critical)
    is LinuxPanel.Installed -> when {
        state.error != null -> LinuxStateLine(stringResource(R.string.workspace_linux_error_title), Tone.Critical)
        state.update?.finished == false -> LinuxStateLine(stringResource(R.string.workspace_linux_report_pending_title), Tone.Caution)
        panel.killed != null -> LinuxStateLine(stringResource(R.string.workspace_linux_kill_title), Tone.Caution)
        else -> LinuxStateLine(stringResource(R.string.workspace_files_row_meta, stringResource(R.string.workspace_linux_chip_ready), readyDetail(panel)), Tone.Brand)
    }
}

@Composable
private fun readyDetail(panel: LinuxPanel.Installed): String {
    val to = panel.updateTo
    return when {
        panel.running.isNotEmpty() -> pluralStringResource(R.plurals.workspace_linux_programs_running, panel.running.size, panel.running.size)
        to != null -> stringResource(R.string.workspace_linux_update_available_title, to)
        else -> stringResource(R.string.workspace_linux_programs_none)
    }
}

/** Workspace's one row about Linux: its state in words, the progress while something installs, and [onOpen] its page. */
@Composable
internal fun LinuxRow(onOpen: () -> Unit, modifier: Modifier = Modifier, viewModel: LinuxViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LinuxStateRow(state, onOpen, modifier)
}

/** [LinuxRow] for [state]. */
@Composable
internal fun LinuxStateRow(state: LinuxUiState, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val line = linuxStateLine(state)
    val needsYou = line.tone == Tone.Caution || line.tone == Tone.Critical
    JoinedPiece(0, 1, modifier, color = if (needsYou) line.tone.fill() else Locus.colors.card) {
        Column {
            ListRow(
                title = stringResource(R.string.workspace_linux_title),
                subtitle = line.text,
                subtitleMaxLines = LINE_LINES,
                leading = { ShapedIcon(if (needsYou) LocusIcons.Alert else LocusIcons.Terminal, tone = line.tone) },
                trailing = { RowChevron() },
                onClick = onOpen,
                strong = true,
            )
            (state.panel as? LinuxPanel.Working)?.let { WorkingMeter(it, MeterSize.Small, Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.lg)) }
        }
    }
}

/** How far a running operation is, named for TalkBack. */
@Composable
internal fun WorkingMeter(panel: LinuxPanel.Working, size: MeterSize, modifier: Modifier = Modifier) = Meter(
    panel.fraction, modifier,
    tone = Tone.Brand,
    size = size,
    contentDescription = stringResource(R.string.workspace_linux_working_description, workingLabel(panel.operation), panel.step.asString()),
)

/** Room for the longest line at a large font; at a normal one it's one or two. */
private const val LINE_LINES = 4
