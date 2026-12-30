package dev.locus.feature.workspace.linux

import android.text.format.Formatter
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.linux.LinuxOperation
import dev.locus.core.data.linux.LinuxPackage
import dev.locus.core.data.linux.LinuxPanel
import dev.locus.core.data.linux.PackageState
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.FixWithAgentButton
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LinuxConsentSheet
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.RowCheckbox
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WorkingMark
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.checkChoice
import dev.locus.core.designsystem.color
import dev.locus.core.designsystem.rememberFixWithAgent
import dev.locus.core.designsystem.screenContentPadding
import dev.locus.core.model.FixRequest
import dev.locus.feature.workspace.HeatNotice
import dev.locus.feature.workspace.R

/**
 * [LinuxPage] as a screen of its own, opened from Workspace's Linux row and from wherever Linux is needed; with what it
 * asks: the install notice before anything is downloaded (docs/design/linux-setup.md, "Consent") and the question on a
 * metered connection.
 */
@Composable
fun LinuxRoute(onBack: () -> Unit, onOpenTerminal: () -> Unit, onOpenHealth: () -> Unit, viewModel: LinuxViewModel = hiltViewModel()) {
    val consent by viewModel.consent.asking.collectAsStateWithLifecycle()
    SheetFor(consent) { LinuxConsentSheet(it.summary.asString(), onAccept = viewModel.consent::accept, onDismiss = viewModel.consent::dismiss) }
    MeteredQuestion(viewModel.metered)
    LinuxOutcome(viewModel)
    val hot by viewModel.heatServices.collectAsStateWithLifecycle()
    LocusScreen(
        stringResource(R.string.workspace_linux_title),
        onBack = onBack,
        largeTitle = true,
        bottomBar = { if (hot.isNotEmpty()) HeatNotice(hot, onDismiss = viewModel::dismissHeatServices, onStop = viewModel::stopServicesForHeat) },
    ) { padding -> LinuxPage(screenContentPadding(padding), onOpenTerminal, onOpenHealth, viewModel) }
}

/** Says once how the last operation went, on the Linux page and at Workspace's top. */
@Composable
internal fun LinuxOutcome(viewModel: LinuxViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val feedback = Locus.feedback
    val resources = LocalResources.current
    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        feedback.show(message.asString(resources))
        viewModel.messageShown()
    }
}

/**
 * Workspace → Linux (docs/design/linux-setup.md): its state on one surface with the one thing to do there (install, open
 * the terminal, try again), then the running programs, the tools to add, and looking after it.
 */
@Composable
internal fun LinuxPage(
    padding: PaddingValues,
    onOpenTerminal: () -> Unit,
    onOpenHealth: (() -> Unit)?,
    viewModel: LinuxViewModel = hiltViewModel(),
    state: LinuxUiState = viewModel.uiState.collectAsStateWithLifecycle().value,
) {
    var removing by rememberSaveable { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        when (val panel = state.panel) {
            is LinuxPanel.Unavailable -> item(key = "state") {
                StateSurface(Tone.Neutral) {
                    StateHeader(stringResource(R.string.workspace_linux_chip_unavailable), Tone.Neutral, icon = LocusIcons.Terminal)
                    SupportingText(panel.reason.asString(), Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting)
                }
            }
            is LinuxPanel.NotInstalled -> notInstalled(panel, state, viewModel)
            is LinuxPanel.Working -> item(key = "state") { Working(panel, viewModel::cancel) }
            is LinuxPanel.Failed -> item(key = "state") { InstallFailed(panel.reason.asString(), viewModel::install) }
            is LinuxPanel.Installed -> {
                installed(panel, state, viewModel, onOpenTerminal)
                item(key = "manage") {
                    Manage(onOpenHealth, viewModel::repair, onReinstall = { viewModel.updates.ask(update = panel.updateTo != null) }, onRemove = { removing = true })
                }
            }
        }
    }
    (state.panel as? LinuxPanel.Installed)?.let { panel ->
        SheetFor(state.updateSheet?.let { it to panel }) { (sheet, on) ->
            UpdateSheetView(sheet, to = on.updateTo ?: on.version, onConfirm = viewModel::reinstall, onDismiss = viewModel.updates::close)
        }
    }
    SheetWhen(removing) {
        ConfirmSheet(
            title = stringResource(R.string.workspace_linux_remove_title),
            message = stringResource(R.string.workspace_linux_remove_message),
            confirmLabel = stringResource(R.string.workspace_linux_remove),
            tone = Tone.Critical,
            onConfirm = { removing = false; viewModel.remove() },
            onDismiss = { removing = false },
        )
    }
}

@Composable
internal fun workingLabel(operation: LinuxOperation) = stringResource(
    when (operation) {
        LinuxOperation.Install -> R.string.workspace_linux_working_install
        LinuxOperation.Reinstall -> R.string.workspace_linux_working_reinstall
        LinuxOperation.Update -> R.string.workspace_linux_working_update
        LinuxOperation.Repair -> R.string.workspace_linux_working_repair
        LinuxOperation.Remove -> R.string.workspace_linux_working_remove
        LinuxOperation.Packages -> R.string.workspace_linux_working_packages
    },
)

private fun LazyListScope.notInstalled(panel: LinuxPanel.NotInstalled, state: LinuxUiState, viewModel: LinuxViewModel) {
    item(key = "state") {
        Subject(null, stringResource(R.string.workspace_health_not_installed_title)) {
            Text(stringResource(R.string.workspace_linux_intro), Modifier.padding(top = Spacing.sm), style = LocusType.rowSupporting)
            SupportingText(panel.estimate.summary.asString(), Modifier.padding(top = Spacing.sm))
            val install = stringResource(DesignR.string.common_install_linux)
            MainButton(
                if (state.selected.isEmpty()) install else pluralStringResource(R.plurals.workspace_linux_install_and_tools, state.selected.size, install, state.selected.size),
                viewModel::install,
                Modifier.fillMaxWidth().padding(top = Spacing.xl),
            )
        }
    }
    item(key = "tools") {
        SectionLabel(stringResource(R.string.workspace_linux_tools_to_add), large = true)
        Tools(state, viewModel::toggle)
    }
    item(key = "notes") {
        SectionNote(stringResource(R.string.workspace_linux_source_note), Modifier.padding(top = Spacing.lg))
        SectionNote(stringResource(R.string.workspace_linux_install_note), Modifier.padding(top = Spacing.sm))
    }
}

/** The accent's surface for what this page is about: a [label] over a large [title], as Settings shows the model. */
@Composable
private fun Subject(label: String?, title: String, tone: Tone = Tone.Brand, content: @Composable ColumnScope.() -> Unit) = StateSurface(tone) {
    if (label != null) Text(label, style = LocusType.label)
    Text(title, Modifier.semantics { heading() }, style = LocusType.bigValue)
    content()
}

@Composable
private fun Working(panel: LinuxPanel.Working, onCancel: () -> Unit) {
    StateSurface(Tone.Neutral, quietEnd = panel.cancellable) {
        WorkingMark(Modifier.padding(bottom = Spacing.md))
        Text(workingLabel(panel.operation), Modifier.semantics { heading() }, style = LocusType.bigValue)
        SupportingText(panel.step.asString(), Modifier.padding(top = Spacing.xs), style = LocusType.rowSupporting)
        WorkingMeter(panel, MeterSize.Large, Modifier.padding(top = Spacing.lg))
        if (panel.cancellable) {
            SupportingText(stringResource(R.string.workspace_linux_working_note), Modifier.padding(top = Spacing.lg))
            TextButton(onClick = onCancel, Modifier.align(Alignment.CenterHorizontally)) { Text(stringResource(R.string.workspace_linux_cancel)) }
        }
    }
}

@Composable
private fun InstallFailed(reason: String, onRetry: () -> Unit) {
    val title = stringResource(R.string.workspace_linux_failed_title)
    val fix = rememberFixWithAgent(FixRequest.Kind.LINUX_SETUP)
    StateSurface(Tone.Critical, quietEnd = fix != null) {
        StateHeader(title, Tone.Critical, icon = LocusIcons.Alert)
        Text(reason, Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting)
        MainButton(stringResource(DesignR.string.common_try_again), onRetry, Modifier.fillMaxWidth().padding(top = Spacing.xl))
        if (fix != null) FixWithAgentButton(fix, { LinuxFix.setupFailed(title, reason) }, Modifier.align(Alignment.CenterHorizontally))
    }
}

private fun LazyListScope.installed(panel: LinuxPanel.Installed, state: LinuxUiState, viewModel: LinuxViewModel, onOpenTerminal: () -> Unit) {
    linuxNotices(panel, state, viewModel)
    // What needs the person comes first and keeps the one filled button; then Linux itself stays neutral.
    val calm = state.error == null && panel.killed == null && state.update?.let { it.finished && it.failed.isEmpty() } != false
    item(key = "state") {
        Subject(
            stringResource(R.string.workspace_linux_chip_ready),
            stringResource(R.string.workspace_linux_alpine_version, panel.version),
            tone = if (calm) Tone.Brand else Tone.Neutral,
        ) {
            val used = panel.diskBytes?.let { stringResource(R.string.workspace_linux_used, Formatter.formatShortFileSize(LocalContext.current, it)) }
                ?: stringResource(R.string.workspace_linux_checking)
            val programs = if (panel.running.isEmpty()) stringResource(R.string.workspace_linux_programs_none)
            else pluralStringResource(R.plurals.workspace_linux_programs_running, panel.running.size, panel.running.size)
            Text(stringResource(R.string.workspace_files_row_meta, used, programs), Modifier.padding(top = Spacing.xs), style = LocusType.rowSupporting)
            SupportingText(stringResource(R.string.workspace_linux_subtitle), Modifier.padding(top = Spacing.xs))
            MainButton(stringResource(R.string.workspace_linux_open_terminal), onOpenTerminal, Modifier.fillMaxWidth().padding(top = Spacing.xl), icon = LocusIcons.Terminal, tonal = !calm)
        }
    }
    panel.updateTo?.takeIf { state.update?.finished != false }?.let { to ->
        item(key = "update") { UpdateOffer(panel.version, to, onUpdate = { viewModel.updates.ask(update = true) }, Modifier.padding(top = Spacing.md)) }
    }
    if (panel.running.isNotEmpty()) item(key = "programs") { Programs(panel, viewModel::stopService) }
    if (LinuxPackage.entries.any { state.packages[it] != PackageState.Installed }) item(key = "tools") {
        SectionLabel(stringResource(R.string.workspace_linux_add_tools), large = true)
        Tools(state, viewModel::toggle)
        if (state.selected.isNotEmpty()) {
            MainButton(
                pluralStringResource(R.plurals.workspace_linux_install_tools, state.selected.size, state.selected.size),
                viewModel::install,
                Modifier.fillMaxWidth().padding(top = Spacing.md),
                tonal = true,
            )
        }
    }
}

/** What runs in Linux now, each with its command and Stop. */
@Composable
private fun Programs(panel: LinuxPanel.Installed, onStop: (String) -> Unit) {
    SectionLabel(stringResource(R.string.workspace_linux_programs_title), large = true)
    JoinedList {
        panel.running.forEach { service ->
            piece {
                ListRow(
                    service.id,
                    meta = { SupportingText(service.command, style = LocusType.path, maxLines = 2) },
                    trailing = {
                        val stop = stringResource(R.string.workspace_linux_service_stop, service.id)
                        TextButton(onClick = { onStop(service.id) }, Modifier.semantics { contentDescription = stop }) { Text(stringResource(R.string.workspace_health_service_stop)) }
                    },
                    strong = true,
                )
            }
        }
    }
}

/** The offered tools: ticked to install, and last those already there. */
@Composable
private fun Tools(state: LinuxUiState, onToggle: (LinuxPackage) -> Unit) {
    JoinedList {
        LinuxPackage.entries.sortedBy { state.packages[it] == PackageState.Installed }.forEach { p ->
            piece {
                val note = stringResource(p.noteRes)
                when (val pkg = state.packages[p]) {
                    PackageState.Installed -> ListRow(
                        p.label,
                        subtitle = note,
                        // In a checkbox's place, so the two kinds of row line up.
                        trailing = {
                            Box(Modifier.size(Sizes.touchTarget), contentAlignment = Alignment.Center) {
                                Icon(LocusIcons.Check, contentDescription = stringResource(R.string.workspace_linux_package_installed, p.label), tint = Tone.Live.color())
                            }
                        },
                        strong = true,
                    )
                    else -> ListRow(
                        p.label, Modifier.checkChoice(p in state.selected) { onToggle(p) },
                        subtitle = (pkg as? PackageState.Failed)?.let { stringResource(R.string.workspace_linux_package_failed_note, it.detail.asString().lineSequence().firstOrNull().orEmpty()) } ?: note,
                        subtitleMaxLines = 3,
                        trailing = { RowCheckbox(p in state.selected) },
                        strong = true,
                    )
                }
            }
        }
    }
}

/** Looking after Linux: its health, then Repair, Reinstall and Remove, each saying what stays. */
@Composable
private fun Manage(onOpenHealth: (() -> Unit)?, onRepair: () -> Unit, onReinstall: () -> Unit, onRemove: () -> Unit) {
    SectionLabel(stringResource(R.string.workspace_linux_manage_title), large = true)
    JoinedList {
        if (onOpenHealth != null) piece {
            ListRow(
                stringResource(R.string.workspace_linux_health),
                leading = { ShapedIcon(LocusIcons.Activity) },
                trailing = { RowChevron() }, onClick = onOpenHealth, strong = true,
            )
        }
        piece {
            ListRow(
                stringResource(R.string.workspace_linux_repair), subtitle = stringResource(R.string.workspace_linux_repair_summary), subtitleMaxLines = SUMMARY_LINES,
                leading = { ShapedIcon(LocusIcons.Tool) }, onClick = onRepair, strong = true,
            )
        }
        piece {
            ListRow(
                stringResource(R.string.workspace_linux_reinstall), subtitle = stringResource(R.string.workspace_linux_reinstall_summary), subtitleMaxLines = SUMMARY_LINES,
                leading = { ShapedIcon(LocusIcons.Regenerate) }, onClick = onReinstall, strong = true,
            )
        }
        piece {
            ListRow(
                stringResource(R.string.workspace_linux_remove), subtitle = stringResource(R.string.workspace_linux_remove_summary), subtitleMaxLines = SUMMARY_LINES,
                leading = { ShapedIcon(LocusIcons.Trash) }, onClick = onRemove, strong = true,
            )
        }
    }
}

/** Room for a summary at the largest font; at a normal one it's two or three lines. */
private const val SUMMARY_LINES = 8
