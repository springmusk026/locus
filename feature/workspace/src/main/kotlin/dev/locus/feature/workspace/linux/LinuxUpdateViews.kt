package dev.locus.feature.workspace.linux

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.linux.LinuxPanel
import dev.locus.core.data.linux.LinuxUpdatePreview
import dev.locus.core.data.linux.LinuxUpdateReport
import dev.locus.core.data.linux.ReinstallFailure
import dev.locus.core.data.linux.ReinstallProblem
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.workspace.R

/*
 * The Linux card's update and reinstall parts (docs/design/linux-setup.md, "Updates keep your home"):
 * the newer release this build brings, the sheet that says what's kept, put back and backed up before
 * anything is downloaded, and afterwards the summary, or what's still to put back with Finish.
 */

/** This build brings Alpine [to]; [from] is installed. */
@Composable
internal fun UpdateAvailableBanner(from: String, to: String, onUpdate: () -> Unit) {
    Banner(
        stringResource(R.string.workspace_linux_update_available_message, from),
        Tone.Info,
        title = stringResource(R.string.workspace_linux_update_available_title, to),
        actionsBelow = true,
    ) {
        TextButton(onClick = onUpdate) { Text(stringResource(R.string.workspace_linux_update_review)) }
    }
}

/**
 * Before an update ([UpdateSheet.update]) to [to], or a reinstall: what stays, what's installed again
 * (downloaded, so it needs the internet) and what goes to the backup. Confirm runs it.
 */
@Composable
internal fun UpdateSheetView(sheet: UpdateSheet, to: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ConfirmSheet(
        title = if (sheet.update) stringResource(R.string.workspace_linux_update_title, to) else stringResource(R.string.workspace_linux_reinstall_title),
        message = stringResource(R.string.workspace_linux_update_sheet_message, to),
        confirmLabel = stringResource(if (sheet.update) R.string.workspace_linux_update_confirm else R.string.workspace_linux_reinstall),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmEnabled = sheet.preview != null || sheet.failed,
    ) {
        val preview = sheet.preview
        when {
            preview != null -> PreviewRows(preview)
            sheet.failed -> SupportingText(stringResource(R.string.workspace_linux_update_preview_failed), style = LocusType.rowSupporting)
            else -> {
                SupportingText(stringResource(R.string.workspace_linux_update_loading), style = LocusType.rowSupporting)
                Meter(null, tone = Tone.Live, size = MeterSize.Small, contentDescription = stringResource(R.string.workspace_linux_update_loading))
            }
        }
    }
}

@Composable
private fun PreviewRows(preview: LinuxUpdatePreview) {
    val back = buildList {
        if (preview.packages.isNotEmpty()) {
            add(pluralStringResource(R.plurals.workspace_linux_update_packages, preview.packages.size, preview.packages.size, preview.packages.joinToString(LIST_SEPARATOR)))
        }
        if (preview.agents.isNotEmpty()) add(stringResource(R.string.workspace_linux_update_agents, preview.agents.joinToString(LIST_SEPARATOR)))
    }
    CardGroup {
        ListRow(
            title = stringResource(R.string.workspace_linux_update_kept_title),
            subtitle = stringResource(R.string.workspace_linux_update_kept),
            subtitleMaxLines = MAX_LINES,
            leading = { IconTile(LocusIcons.Folder) },
        )
        GroupDivider(inset = Insets.iconRow)
        ListRow(
            title = stringResource(R.string.workspace_linux_update_put_back_title),
            subtitle = if (back.isEmpty()) {
                stringResource(R.string.workspace_linux_update_nothing_back)
            } else {
                (back + stringResource(R.string.workspace_linux_update_network_note)).joinToString("\n")
            },
            subtitleMaxLines = MAX_LINES,
            leading = { IconTile(LocusIcons.Regenerate) },
        )
        if (preview.backedUp.isNotEmpty()) {
            GroupDivider(inset = Insets.iconRow)
            ListRow(
                title = stringResource(R.string.workspace_linux_update_backup_title),
                subtitle = stringResource(R.string.workspace_linux_update_backup, paths(preview.backedUp)),
                subtitleMaxLines = MAX_LINES,
                leading = { IconTile(LocusIcons.Restore) },
            )
        }
    }
}

/**
 * After an update or reinstall: what came back, what didn't and why, and where the old settings are
 * (dismissable, with Try again for the packages that failed); or, while some wait (offline, stopped),
 * what's left with Finish. [busy] while something runs.
 */
@Composable
internal fun UpdateReportBanner(report: LinuxUpdateReport, busy: Boolean, onFinish: () -> Unit, onDismiss: () -> Unit, onTryAgain: () -> Unit = {}) {
    val lines = buildList {
        add(stringResource(R.string.workspace_linux_report_kept))
        if (report.reinstalled.isNotEmpty()) add(stringResource(R.string.workspace_linux_report_back, report.reinstalled.joinToString(LIST_SEPARATOR)))
        if (report.failed.isNotEmpty()) add(stringResource(R.string.workspace_linux_report_failed, report.failed.map { failure(it, report.to) }.joinToString(LIST_SEPARATOR)))
        if (!report.finished && report.pending.isNotEmpty()) add(stringResource(R.string.workspace_linux_report_pending, report.pending.joinToString(LIST_SEPARATOR)))
        if (report.backup != null && report.backedUp.isNotEmpty()) add(stringResource(R.string.workspace_linux_report_backup, paths(report.backedUp), report.backup.orEmpty()))
    }
    Banner(
        lines.joinToString("\n"),
        if (report.finished && report.failed.isEmpty()) Tone.Live else Tone.Caution,
        title = reportTitle(report),
        actionsBelow = true,
        onDismiss = onDismiss.takeIf { report.finished && !busy },
        actions = when {
            !report.finished -> ({ TextButton(onClick = onFinish, enabled = !busy) { Text(stringResource(R.string.workspace_linux_report_finish)) } })
            report.failedPackages.isNotEmpty() -> ({ TryAgainButton(report.failedPackages.size, busy, onTryAgain) })
            else -> null
        },
    )
}

@Composable
private fun reportTitle(report: LinuxUpdateReport): String = when {
    !report.finished -> stringResource(R.string.workspace_linux_report_pending_title)
    report.isUpdate -> stringResource(R.string.workspace_linux_report_updated_title, report.to)
    else -> stringResource(R.string.workspace_linux_report_reinstalled_title)
}

/** Installs the failed packages again; TalkBack says how many. */
@Composable
private fun TryAgainButton(count: Int, busy: Boolean, onClick: () -> Unit) {
    val description = pluralStringResource(R.plurals.workspace_linux_report_try_again_description, count, count)
    TextButton(onClick = onClick, enabled = !busy, modifier = Modifier.semantics { contentDescription = description }) {
        Text(stringResource(R.string.workspace_linux_report_try_again))
    }
}

@Composable
private fun failure(f: ReinstallFailure, release: String): String = when (f.problem) {
    ReinstallProblem.Missing -> stringResource(R.string.workspace_linux_report_missing, f.name, release)
    ReinstallProblem.TimedOut -> stringResource(R.string.workspace_linux_report_timed_out, f.name)
    ReinstallProblem.UnknownAgent -> stringResource(R.string.workspace_linux_report_unknown_agent, f.name)
    ReinstallProblem.Locked -> stringResource(R.string.workspace_linux_report_locked, f.name)
    ReinstallProblem.Failed -> if (f.detail.isEmpty()) f.name else stringResource(R.string.workspace_linux_report_failed_detail, f.name, f.detail)
}

/** `etc`, `usr/local` → "/etc, /usr/local". */
private fun paths(folders: List<String>) = folders.joinToString(LIST_SEPARATOR) { "/$it" }

/** Between names of packages, agents and folders: code names, so not translated. */
private const val LIST_SEPARATOR = ", "
// Room for the text at the largest font size; a long package list still ends in an ellipsis.
private const val MAX_LINES = 12

/** Above the card's facts: the last update's report, and the newer release this build brings once that's done. */
@Composable
internal fun UpdateNotices(panel: LinuxPanel.Installed, report: LinuxUpdateReport?, control: LinuxUpdateControl) {
    report?.let { UpdateReportBanner(it, busy = false, onFinish = control::finish, onDismiss = control::dismiss, onTryAgain = control::tryAgain) }
    val to = panel.updateTo
    if (to != null && report?.finished != false) UpdateAvailableBanner(panel.version, to, onUpdate = { control.ask(update = true) })
}
