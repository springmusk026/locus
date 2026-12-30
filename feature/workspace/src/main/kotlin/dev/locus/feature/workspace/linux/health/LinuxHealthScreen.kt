package dev.locus.feature.workspace.linux.health

import android.content.Intent
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.AmountRow
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.ErrorState
import dev.locus.core.designsystem.FixWithAgentButton
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.color
import dev.locus.core.designsystem.meterFraction
import dev.locus.core.designsystem.meterPercent
import dev.locus.core.designsystem.relativeTimeInSentence
import dev.locus.core.designsystem.rememberFixWithAgent
import dev.locus.core.designsystem.wordList
import dev.locus.core.linux.AndroidKill
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.HealthCheck
import dev.locus.core.linux.HealthLevel
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.LinuxFix
import dev.locus.core.linux.LinuxHealth
import dev.locus.core.linux.LinuxReport
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.model.FixRequest
import dev.locus.feature.workspace.R
import dev.locus.feature.workspace.linux.asString
import dev.locus.feature.workspace.linux.toUiText
import kotlinx.coroutines.launch

/**
 * The Linux health screen (docs/design/linux-health.md), opened from the Workspace's Linux card: a
 * summary, top to bottom: the verdict with the worst problem and its fix, the other problems, storage, memory (a warning
 * only when it's low), services, and the packages as one row that opens [onOpenPackages]. Long lists
 * (passed checks, folders, processes) show their top few until "Show all" ([HealthSummary]).
 *
 * [onOpenTerminal] opens the terminal; [onSetUpLinux] goes back to the Linux card when Linux isn't
 * installed, which is where it's installed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinuxHealthRoute(
    onBack: () -> Unit,
    onOpenTerminal: () -> Unit,
    onSetUpLinux: () -> Unit,
    onOpenPackages: () -> Unit,
    viewModel: LinuxHealthViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val feedback = Locus.feedback
    val resources = LocalResources.current
    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        feedback.show(message.text.asString(resources), if (message.problem) Tone.Critical else Tone.Neutral)
        viewModel.messageShown()
    }
    var confirm by rememberSaveable { mutableStateOf<String?>(null) }
    var phantomHelp by rememberSaveable { mutableStateOf(false) }
    val report = state.report
    val fixes = FixActions(
        run = { check ->
            when (check.fix) {
                LinuxFix.Repair -> viewModel.repair()
                LinuxFix.Reinstall -> confirm = CONFIRM_REINSTALL
                LinuxFix.CleanCaches -> confirm = CONFIRM_CLEAN
                LinuxFix.PhantomHelp -> phantomHelp = true
                LinuxFix.RestartService, LinuxFix.StartService -> check.target?.let(viewModel::restartService)
                LinuxFix.ResetDns -> viewModel.resetDns()
                LinuxFix.OpenTerminal -> onOpenTerminal()
                null -> Unit
            }
        },
        busy = { fix ->
            when (fix) {
                LinuxFix.Repair -> state.repairing
                LinuxFix.CleanCaches -> state.busy == LinuxHealthUiState.Busy.Clean
                LinuxFix.ResetDns -> state.busy == LinuxHealthUiState.Busy.Dns
                LinuxFix.RestartService, LinuxFix.StartService -> state.busy == LinuxHealthUiState.Busy.Restart
                else -> false
            }
        },
        anyBusy = state.busy != null || state.repairing,
    )

    LocusScreen(
        stringResource(R.string.workspace_health_title),
        onBack = onBack,
        largeTitle = true,
        actions = {
            if (state.status == LinuxStatus.Ready) {
                IconButton(onClick = { viewModel.refresh() }, enabled = !state.loading && !state.refreshing) {
                    Icon(LocusIcons.Regenerate, contentDescription = stringResource(R.string.workspace_health_check_again))
                }
            }
        },
    ) { padding ->
        val body = Modifier.padding(padding)
        when (val status = state.status) {
            is LinuxStatus.Unavailable -> EmptyState(
                title = stringResource(R.string.workspace_health_unavailable_title),
                body = status.reasonText.asString(),
                modifier = body,
                icon = LocusIcons.Terminal,
            )
            is LinuxStatus.Installing -> Column(body.fillMaxSize().padding(Spacing.xxl), verticalArrangement = Arrangement.Center) {
                Text(stringResource(R.string.workspace_health_installing), style = LocusType.stateTitle, modifier = Modifier.semantics { heading() })
                val step = status.stepText.asString()
                SupportingText(step, Modifier.padding(top = Spacing.xs, bottom = Spacing.md))
                Meter(status.fraction, size = MeterSize.Medium, contentDescription = status.fraction?.let { stringResource(R.string.workspace_health_installing_progress, step, meterPercent(it)) } ?: step)
            }
            LinuxStatus.NotInstalled, is LinuxStatus.Failed -> EmptyState(
                title = stringResource(R.string.workspace_health_not_installed_title),
                body = if (status is LinuxStatus.Failed) {
                    stringResource(R.string.workspace_health_install_failed, status.message)
                } else {
                    stringResource(R.string.workspace_health_not_installed_body)
                },
                modifier = body,
                icon = LocusIcons.Terminal,
                action = { MainButton(stringResource(R.string.workspace_health_set_up), onSetUpLinux) },
            )
            LinuxStatus.Ready -> when {
                report == null && state.error != null -> ErrorState(
                    title = stringResource(R.string.workspace_health_no_answer_title),
                    // What to do first; the raw reason stays, last, for anyone reporting it.
                    message = state.error?.asString()?.takeIf { it.isNotBlank() }
                        ?.let { stringResource(R.string.workspace_health_no_answer_with_details, it) }
                        ?: stringResource(R.string.workspace_health_no_answer_message),
                    onRetry = { viewModel.refresh() },
                    modifier = body,
                    retrying = state.loading,
                    // The same repair as the Linux card's; when it ends the screen says how it went and checks again.
                    action = {
                        MainButton(
                            stringResource(if (state.repairing) R.string.workspace_health_repairing else R.string.workspace_health_repair),
                            { viewModel.repair() }, enabled = !state.loading, busy = state.repairing, tonal = true,
                        )
                    },
                )
                report == null -> LoadingState(body)
                else -> PullToRefreshBox(
                    isRefreshing = state.refreshing,
                    onRefresh = { viewModel.refresh() },
                    modifier = body.fillMaxSize(),
                ) {
                    HealthContent(state, report, fixes, viewModel, onOpenPackages)
                }
            }
        }
    }

    SheetFor(confirm?.let { it to report?.storage?.cacheBytes }) { (open, cacheBytes) ->
        when (open) {
            CONFIRM_CLEAN -> ConfirmSheet(
                title = stringResource(R.string.workspace_health_clean_title),
                message = stringResource(
                    R.string.workspace_health_clean_message,
                    cacheBytes?.let { LinuxHealth.bytesText(it).asString() } ?: stringResource(R.string.workspace_health_clean_size_unknown),
                ),
                confirmLabel = stringResource(R.string.workspace_health_clean),
                onConfirm = { confirm = null; viewModel.cleanCaches() },
                onDismiss = { confirm = null },
            )
            CONFIRM_REINSTALL -> ConfirmSheet(
                title = stringResource(R.string.workspace_health_reinstall_title),
                message = stringResource(R.string.workspace_health_reinstall_message),
                confirmLabel = stringResource(R.string.workspace_health_reinstall),
                tone = Tone.Critical,
                onConfirm = { confirm = null; viewModel.reinstall() },
                onDismiss = { confirm = null },
            )
        }
    }
    SheetWhen(phantomHelp) { PhantomHelpSheet(report?.phantom, onDismiss = { phantomHelp = false }) }
    val consent by viewModel.consent.asking.collectAsStateWithLifecycle()
    SheetFor(consent) { dev.locus.core.designsystem.LinuxConsentSheet(it.summary.asString(), onAccept = viewModel.consent::accept, onDismiss = viewModel.consent::dismiss) }
    // On a metered connection, Reinstall asks first (docs/design/linux-setup.md, "Updates keep your home").
    dev.locus.feature.workspace.linux.MeteredQuestion(viewModel.metered)
}

/** How the checks' buttons run and show progress; one fix at a time. */
private class FixActions(val run: (HealthCheck) -> Unit, val busy: (LinuxFix?) -> Boolean, val anyBusy: Boolean)

@Composable
private fun HealthContent(
    state: LinuxHealthUiState,
    report: LinuxReport,
    fixes: FixActions,
    viewModel: LinuxHealthViewModel,
    onOpenPackages: () -> Unit,
) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm, bottom = Spacing.xxl),
    ) {
        item(key = "verdict") { Verdict(state.checks, report, state.repairing, fixes) }
        item(key = "checks-label") { SectionLabel(stringResource(R.string.workspace_health_checks), large = true) }
        item(key = "checks") { Checks(state, report, fixes, onCheckNetwork = viewModel::checkNetwork) }
        report.storage?.let { storage ->
            item(key = "storage-label") { SectionLabel(stringResource(R.string.workspace_health_storage), large = true) }
            item(key = "storage") { StorageCard(storage, cleaning = state.busy == LinuxHealthUiState.Busy.Clean, enabled = !fixes.anyBusy) { fixes.run(HealthCheck("clean", EngineText.Plain(""), HealthLevel.Ok, EngineText.Plain(""), LinuxFix.CleanCaches)) } }
        }
        if (report.memory != null || report.processes.isNotEmpty()) {
            item(key = "memory-label") { SectionLabel(stringResource(R.string.workspace_health_memory), large = true) }
            item(key = "memory") { MemorySection(report.memory, report.processes) }
        }
        item(key = "services-label") { SectionLabel(stringResource(R.string.workspace_health_services), large = true) }
        item(key = "services") {
            Services(
                report.services,
                busy = state.busy == LinuxHealthUiState.Busy.Restart,
                autostartBusy = state.busyService.takeIf { state.busy == LinuxHealthUiState.Busy.Autostart },
                enabled = !fixes.anyBusy,
                onRestart = viewModel::restartService,
                onStop = viewModel::stopService,
                onAutostart = viewModel::setAutostart,
            )
        }
        item(key = "about") { About(report, onOpenPackages, Modifier.padding(top = Spacing.xl)) }
    }
}

/**
 * The packages as one row (how many the user installed and in all; the list is its own screen), and last which Linux
 * this is, for a report: "Alpine 3.24.3" over "aarch64 · proot 5.4.0".
 */
@Composable
private fun About(report: LinuxReport, onOpenPackages: () -> Unit, modifier: Modifier = Modifier) = JoinedList(modifier) {
    piece {
        ListRow(
            title = stringResource(R.string.workspace_health_packages),
            subtitle = HealthSummary.packagesLine(LocalResources.current, report.packages),
            subtitleMaxLines = 2,
            strong = true,
            onClick = onOpenPackages,
            trailing = { RowChevron() },
        )
    }
    val facts = listOfNotNull(report.alpineVersion?.let { "Alpine $it" }, report.arch, report.runtime.prootVersion?.let { "proot $it" })
    if (facts.isNotEmpty()) piece { ListRow(title = facts.first(), subtitle = facts.drop(1).joinToString(" · ").ifEmpty { null }, strong = true) }
}

/** "Show all 12" / "Show fewer" under a list cut to its top few. */
@Composable
private fun ShowAll(expanded: Boolean, total: Int, onToggle: () -> Unit) {
    TextButton(onClick = onToggle, modifier = Modifier.heightIn(min = Sizes.touchTarget)) {
        Text(if (expanded) stringResource(R.string.workspace_health_show_fewer) else stringResource(R.string.workspace_health_show_all, total))
    }
}

private fun HealthLevel.tone() = when (this) {
    HealthLevel.Ok -> Tone.Live
    HealthLevel.Warning -> Tone.Caution
    HealthLevel.Problem -> Tone.Critical
}

@Composable
private fun HealthLevel.label() = stringResource(
    when (this) {
        HealthLevel.Ok -> R.string.workspace_health_level_ok
        HealthLevel.Warning -> R.string.workspace_health_level_warning
        HealthLevel.Problem -> R.string.workspace_health_level_problem
    },
)

/** How Linux is, on its state's colour: that all is well, or the worst check with what to do about it. */
@Composable
private fun Verdict(checks: List<HealthCheck>, report: LinuxReport, repairing: Boolean, fixes: FixActions) {
    val level = LinuxHealth.overall(checks)
    val worst = HealthSummary.problems(checks).firstOrNull()
    val fix = worst?.fix
    StateSurface(level.tone()) {
        Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            StateHeader(LinuxHealth.headline(checks).asString(), level.tone(), label = if (worst == null) null else level.label(), icon = level.icon())
            if (worst != null) Text(worst.detail.asString(), Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting)
            val problems = checks.count { it.level != HealthLevel.Ok }
            val checkedAgo = relativeTimeInSentence(report.takenAt)
            SupportingText(
                if (problems == 0) {
                    pluralStringResource(R.plurals.workspace_health_verdict_passed, checks.size, checks.size, checkedAgo)
                } else {
                    pluralStringResource(R.plurals.workspace_health_verdict_attention, problems, problems, checks.size, checkedAgo)
                },
                Modifier.padding(top = Spacing.sm),
                style = LocusType.rowSupporting,
            )
        }
        val buttons = Modifier.fillMaxWidth().padding(top = Spacing.lg)
        when {
            repairing -> MainButton(stringResource(R.string.workspace_health_repairing), {}, buttons, busy = true)
            fix != null -> {
                val label = stringResource(fix.labelRes)
                val description = stringResource(R.string.workspace_health_fix_description, label, worst.title.asString())
                val run = ButtonSpec(label, { fixes.run(worst) }, Modifier.semantics { contentDescription = description }, enabled = !fixes.anyBusy || fixes.busy(fix), busy = fixes.busy(fix))
                VerdictButtons(HealthSummary.crashed(report, worst), run, buttons)
            }
        }
    }
}

/** What to do about the worst check: its fix, and after a crash also the agent its line tells the person to ask. */
@Composable
private fun VerdictButtons(crashed: LinuxEnvironment.ServiceStatus?, fix: ButtonSpec, modifier: Modifier = Modifier) {
    val ask = rememberFixWithAgent(FixRequest.Kind.SERVICE)
    if (crashed == null || ask == null) {
        MainButton(fix.label, fix.onClick, modifier.then(fix.modifier), enabled = fix.enabled, busy = fix.busy)
    } else {
        val what = stringResource(R.string.workspace_health_service_description, crashed.id, serviceView(crashed).label.asString())
        JoinedButtons(ButtonSpec(ask.label, { ask.run(serviceFixRequest(crashed, what)) }), fix, modifier, mainWeight = 1f)
    }
}

/** The checks [Verdict] doesn't show: the other problems, what passed as one row, and the internet check. */
@Composable
private fun Checks(state: LinuxHealthUiState, report: LinuxReport, fixes: FixActions, onCheckNetwork: () -> Unit) {
    var showPassed by rememberSaveable { mutableStateOf(false) }
    val passed = HealthSummary.passed(state.checks)
    JoinedList {
        HealthSummary.problems(state.checks).drop(1).forEach { check -> piece { CheckRow(check, fixes) } }
        if (passed.isNotEmpty()) piece {
            ListRow(
                title = pluralStringResource(R.plurals.workspace_health_checks_passed, passed.size, passed.size),
                titleMaxLines = 2,
                subtitle = LocalResources.current.wordList(passed.map { it.title.asString() }),
                subtitleMaxLines = 2,
                leading = { Icon(LocusIcons.Check, contentDescription = null, tint = Tone.Live.color()) },
                onClick = { showPassed = !showPassed },
                trailing = { Text(stringResource(if (showPassed) R.string.workspace_health_hide else R.string.workspace_health_show), Modifier.padding(end = Spacing.md), style = LocusType.label, color = MaterialTheme.colorScheme.primary) },
                strong = true,
            )
        }
        if (showPassed) passed.forEach { check -> piece { CheckRow(check, fixes) } }
        if (report.network == null) piece {
            ListRow(
                title = stringResource(R.string.workspace_health_internet),
                subtitle = stringResource(R.string.workspace_health_internet_summary),
                subtitleMaxLines = Int.MAX_VALUE,
                titleMaxLines = 2,
                leading = { Icon(LocusIcons.Globe, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                trailing = {
                    if (state.checkingNetwork) InlineSpinner(contentDescription = stringResource(R.string.workspace_health_checking_network))
                    else TextButton(onClick = onCheckNetwork) { Text(stringResource(R.string.workspace_health_check)) }
                },
                strong = true,
            )
        }
    }
}

private fun HealthLevel.icon() = when (this) {
    HealthLevel.Ok -> LocusIcons.Check
    HealthLevel.Warning -> LocusIcons.Info
    HealthLevel.Problem -> LocusIcons.Alert
}

@Composable
private fun CheckRow(check: HealthCheck, fixes: FixActions) {
    val title = check.title.asString()
    ListRow(
        title = title,
        subtitle = check.detail.asString(),
        titleMaxLines = 2,
        subtitleMaxLines = Int.MAX_VALUE,
        leading = { Icon(check.level.icon(), contentDescription = check.level.label(), tint = check.level.tone().color()) },
        strong = true,
        // The fix sits under the explanation, so the title and detail keep the row's width. Cleaning is on the Caches row.
        meta = check.fix?.takeIf { it != LinuxFix.CleanCaches }?.let { fix ->
            {
                val label = stringResource(fix.labelRes)
                if (fixes.busy(fix)) {
                    InlineSpinner(contentDescription = stringResource(R.string.workspace_health_fix_in_progress, label))
                } else {
                    val fixDescription = stringResource(R.string.workspace_health_fix_description, label, title)
                    TextButton(
                        onClick = { fixes.run(check) },
                        enabled = !fixes.anyBusy,
                        modifier = Modifier.heightIn(min = Sizes.touchTarget).semantics { contentDescription = fixDescription },
                        contentPadding = PaddingValues(),
                    ) { Text(label) }
                }
            }
        },
    )
}

/** The padding of a piece that isn't a [ListRow]. */
private val PiecePadding = Modifier.fillMaxWidth().padding(Spacing.lg)

@Composable
private fun StorageCard(storage: LinuxReport.Storage, cleaning: Boolean, enabled: Boolean, onClean: () -> Unit) {
    var allFolders by rememberSaveable { mutableStateOf(false) }
    JoinedList {
        piece {
            val used = (storage.phoneTotalBytes - storage.phoneFreeBytes).coerceAtLeast(0)
            val fraction = meterFraction(used, storage.phoneTotalBytes)
            Column(PiecePadding, verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(stringResource(R.string.workspace_health_phone_storage), style = LocusType.rowTitleStrong)
                Meter(fraction, size = MeterSize.Large, contentDescription = stringResource(R.string.workspace_health_phone_storage_used, meterPercent(fraction)))
                SupportingText(
                    stringResource(R.string.workspace_health_phone_storage_free, LinuxHealth.bytesText(storage.phoneFreeBytes).asString(), LinuxHealth.bytesText(storage.phoneTotalBytes).asString()),
                    style = LocusType.rowSupporting,
                )
            }
        }
        piece {
            Column(PiecePadding) {
                AmountRow(stringResource(R.string.workspace_health_linux_uses), LinuxHealth.bytesText(storage.linuxBytes).asString())
                if (storage.tmpBytes > 0) AmountRow("/tmp", LinuxHealth.bytesText(storage.tmpBytes).asString(), monoLabel = true)
                HealthSummary.visible(storage.biggest, allFolders).forEach { AmountRow(it.path, LinuxHealth.bytesText(it.bytes).asString(), monoLabel = true) }
                if (HealthSummary.hasMore(storage.biggest)) ShowAll(allFolders, storage.biggest.size) { allFolders = !allFolders }
            }
        }
        piece {
            ListRow(
                stringResource(R.string.workspace_health_caches),
                subtitle = if (storage.caches.isEmpty()) stringResource(R.string.workspace_health_caches_none)
                else storage.caches.map { "${it.path} ${LinuxHealth.bytesText(it.bytes).asString()}" }.joinToString("\n"), // a line each: a path breaks at its slash
                subtitleMaxLines = Int.MAX_VALUE,
                strong = true,
                trailing = {
                    if (cleaning) InlineSpinner(contentDescription = stringResource(R.string.workspace_health_cleaning))
                    else TextButton(onClick = onClean, enabled = enabled && storage.cacheBytes > 0) {
                        Text(if (storage.cacheBytes > 0) stringResource(R.string.workspace_health_clean_size, LinuxHealth.bytesText(storage.cacheBytes).asString()) else stringResource(R.string.workspace_health_clean))
                    }
                },
            )
        }
    }
}

/**
 * Memory as a warning, not a dashboard: a line in words only when the phone is low, then what Linux's programs hold
 * and the biggest few.
 */
@Composable
private fun MemorySection(memory: LinuxReport.Memory?, processes: List<LinuxReport.GuestProcess>) {
    val resources = LocalResources.current
    val warning = HealthSummary.memoryWarning(resources, memory)
    var allProcesses by rememberSaveable { mutableStateOf(false) }
    JoinedList {
        if (warning != null) piece {
            ListRow(
                stringResource(R.string.workspace_health_low_memory), subtitle = warning, titleMaxLines = 2, subtitleMaxLines = Int.MAX_VALUE,
                leading = { Icon(LocusIcons.Info, contentDescription = null, tint = Tone.Caution.color()) }, strong = true,
            )
        }
        piece {
            Column(PiecePadding) {
                if (memory != null && warning == null) {
                    AmountRow(stringResource(R.string.workspace_health_phone_memory), stringResource(R.string.workspace_health_memory_available, LinuxHealth.bytesText(memory.availableBytes).asString()))
                }
                AmountRow(stringResource(R.string.workspace_health_linux_programs), HealthSummary.processesLine(resources, processes))
                HealthSummary.visible(processes, allProcesses).forEach { AmountRow(it.name, LinuxHealth.bytesText(it.rssBytes).asString(), monoLabel = true) }
                if (HealthSummary.hasMore(processes)) ShowAll(allProcesses, processes.size) { allProcesses = !allProcesses }
            }
        }
    }
}

/**
 * What a service's chip says, its tone, and its button. A service a restart ended is neutral: services
 * end with Locus, so that's expected, not a problem (unless it was set to start when Locus opens).
 */
internal data class ServiceView(val label: UiText, val tone: Tone, val action: ServiceAction)

internal enum class ServiceAction(@StringRes val label: Int) {
    Stop(R.string.workspace_health_service_stop),
    Start(R.string.workspace_health_service_start),
    Restart(R.string.workspace_health_service_restart),
}

internal fun serviceView(s: LinuxEnvironment.ServiceStatus): ServiceView = when (s.state) {
    LinuxEnvironment.ServiceState.Running -> ServiceView(UiText.Res(R.string.workspace_health_service_running), Tone.Live, ServiceAction.Stop)
    LinuxEnvironment.ServiceState.Crashed ->
        ServiceView(UiText.Res(R.string.workspace_health_service_crashed, LinuxHealth.exitText(s.exitCode).toUiText()), Tone.Critical, ServiceAction.Restart)
    LinuxEnvironment.ServiceState.KilledByAndroid -> ServiceView(UiText.Res(R.string.workspace_health_service_killed), Tone.Caution, ServiceAction.Restart)
    LinuxEnvironment.ServiceState.StoppedByRestart ->
        if (s.autostart) ServiceView(UiText.Res(R.string.workspace_health_service_didnt_start), Tone.Caution, ServiceAction.Start)
        else ServiceView(UiText.Res(R.string.workspace_health_service_stopped_by_restart), Tone.Neutral, ServiceAction.Start)
    LinuxEnvironment.ServiceState.Finished ->
        ServiceView(UiText.Res(R.string.workspace_health_service_finished), if (s.autostart) Tone.Caution else Tone.Neutral, ServiceAction.Start)
}

/** What "Fix with …" says about a crashed service; its log is read when the draft is made. */
internal fun serviceFixRequest(s: LinuxEnvironment.ServiceStatus, what: String) = FixRequest(
    kind = FixRequest.Kind.SERVICE,
    what = what,
    command = s.command,
    exitCode = s.exitCode,
    serviceId = s.id,
)

@Composable
private fun Services(
    services: List<LinuxEnvironment.ServiceStatus>,
    busy: Boolean,
    /** The service whose "Start when Locus opens" is being saved. */
    autostartBusy: String?,
    enabled: Boolean,
    onRestart: (String) -> Unit,
    onStop: (String) -> Unit,
    onAutostart: (String, Boolean) -> Unit,
) {
    if (services.isEmpty()) {
        SectionNote(stringResource(R.string.workspace_health_services_none))
        return
    }
    JoinedList { services.forEach { s -> piece { ServiceRow(s, busy, autostartBusy == s.id, enabled, onRestart, onStop, onAutostart) } } }
}

/** One service: its state in words, Stop or Start, "Fix with …" after a crash, and whether it starts with Locus. */
@Composable
private fun ServiceRow(
    s: LinuxEnvironment.ServiceStatus,
    busy: Boolean,
    autostartBusy: Boolean,
    enabled: Boolean,
    onRestart: (String) -> Unit,
    onStop: (String) -> Unit,
    onAutostart: (String, Boolean) -> Unit,
) = Column {
    val view = serviceView(s)
    val label = view.label.asString()
    val described = stringResource(R.string.workspace_health_service_description, s.id, label)
    ListRow(
        title = s.id,
        subtitle = s.command,
        subtitleMaxLines = 2,
        strong = true,
        meta = { LocusChip(label, tone = view.tone, dot = s.running, contentDescription = described) },
        trailing = {
            if (busy) {
                InlineSpinner(contentDescription = stringResource(R.string.workspace_health_service_working, s.id))
            } else {
                val actionLabel = stringResource(view.action.label)
                val actionDescription = stringResource(R.string.workspace_health_service_action_description, actionLabel, s.id)
                TextButton(
                    onClick = { if (view.action == ServiceAction.Stop) onStop(s.id) else onRestart(s.id) },
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = Sizes.touchTarget).semantics { contentDescription = actionDescription },
                ) { Text(actionLabel) }
            }
        },
    )
    // A crash: "Fix with …" drafts it with the service's command, exit code and log (docs/design/fix-with-agent.md).
    if (s.state == LinuxEnvironment.ServiceState.Crashed) FixWithAgentButton(FixRequest.Kind.SERVICE, { serviceFixRequest(s, described) }, Modifier.padding(horizontal = Spacing.sm))
    SwitchRow(
        title = stringResource(R.string.workspace_health_autostart),
        subtitle = stringResource(R.string.workspace_health_autostart_summary),
        checked = s.autostart,
        onCheckedChange = { onAutostart(s.id, it) },
        enabled = enabled,
        busy = autostartBusy,
    )
}

/** Why Android stops Linux in the background, and the switch that stops it (from #113's [AndroidKill]). */
@Composable
private fun PhantomHelpSheet(phantom: LinuxReport.Phantom?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    LocusSheet(title = stringResource(R.string.workspace_health_phantom_title), onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            Text(AndroidKill.reasonText.asString(), style = LocusType.rowSupporting)
            Text(AndroidKill.fixLeadText.asString(), style = LocusType.rowSupporting)
            // The command on its own surface, scrolling sideways rather than breaking mid-identifier, with Copy.
            val clipboard = androidx.compose.ui.platform.LocalClipboard.current
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val clipLabel = stringResource(R.string.workspace_clip_adb_command)
            var copied by remember { mutableStateOf(false) }
            CodeSurface(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        AndroidKill.ADB_COMMAND,
                        Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(start = Spacing.sm, top = Spacing.sm, bottom = Spacing.sm),
                        style = LocusType.code,
                        softWrap = false,
                    )
                    IconButton(onClick = {
                        scope.launch {
                            clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(android.content.ClipData.newPlainText(clipLabel, AndroidKill.ADB_COMMAND)))
                            copied = true
                        }
                    }) { Icon(if (copied) LocusIcons.Check else LocusIcons.Copy, contentDescription = stringResource(if (copied) R.string.workspace_health_phantom_copied else R.string.workspace_health_phantom_copy)) }
                }
            }
            val state = when (phantom?.monitorOff) {
                true -> stringResource(R.string.workspace_health_phantom_off)
                false -> stringResource(R.string.workspace_health_phantom_on)
                null -> stringResource(R.string.workspace_health_phantom_unknown)
            }
            SupportingText(if (phantom?.developerOptionsOn == false) stringResource(R.string.workspace_health_phantom_developer_off, state) else state)
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                modifier = Modifier.padding(bottom = Spacing.xl),
            ) {
                Button(
                    onClick = {
                        runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            .recoverCatching { context.startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    },
                    modifier = Modifier.heightIn(min = Sizes.touchTarget),
                ) { Text(stringResource(R.string.workspace_health_phantom_developer_options)) }
                TextButton(onClick = { runCatching { uri.openUri(AndroidKill.HELP_URL) } }, modifier = Modifier.heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.workspace_health_phantom_guide)) }
            }
        }
    }
}

private const val CONFIRM_CLEAN = "clean"
private const val CONFIRM_REINSTALL = "reinstall"
