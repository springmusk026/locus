package dev.locus.feature.workspace.linux

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.linux.LinuxUpdatePreview
import dev.locus.core.data.linux.LinuxUpdateReport
import dev.locus.core.data.linux.ReinstallFailure
import dev.locus.core.data.linux.ReinstallProblem
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.workspace.R

/*
 * The Linux card's update and reinstall parts (docs/design/linux-setup.md, "Updates keep your home"):
 * the newer release this build brings, the sheet that says what's kept, put back and backed up before
 * anything is downloaded, and afterwards the summary, or what's still to put back with Finish.
 */

/** The newer release this build brings: Alpine [to], while [from] is installed. An offer, opening the sheet that says what stays. */
@Composable
internal fun UpdateOffer(from: String, to: String, onUpdate: () -> Unit, modifier: Modifier = Modifier) {
    JoinedPiece(0, 1, modifier, color = MaterialTheme.colorScheme.secondaryContainer) {
        ListRow(
            stringResource(R.string.workspace_linux_update_available_title, to),
            subtitle = stringResource(R.string.workspace_linux_update_available_message, from),
            subtitleMaxLines = MAX_LINES,
            titleMaxLines = 2,
            leading = { Icon(LocusIcons.Import, contentDescription = null) },
            trailing = { RowChevron() },
            onClick = onUpdate,
            strong = true,
        )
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
    JoinedList {
        piece { UpdatePart(R.string.workspace_linux_update_kept_title, stringResource(R.string.workspace_linux_update_kept), LocusIcons.Folder) }
        piece {
            UpdatePart(
                R.string.workspace_linux_update_put_back_title,
                if (back.isEmpty()) stringResource(R.string.workspace_linux_update_nothing_back)
                else (back + stringResource(R.string.workspace_linux_update_network_note)).joinToString("\n"),
                LocusIcons.Regenerate,
            )
        }
        if (preview.backedUp.isNotEmpty()) {
            piece { UpdatePart(R.string.workspace_linux_update_backup_title, stringResource(R.string.workspace_linux_update_backup, paths(preview.backedUp)), LocusIcons.Restore) }
        }
    }
}

@Composable
private fun UpdatePart(@StringRes title: Int, text: String, icon: ImageVector) =
    ListRow(stringResource(title), subtitle = text, subtitleMaxLines = MAX_LINES, leading = { ShapedIcon(icon) }, strong = true)

/**
 * After an update or reinstall: what came back, what didn't and why, and where the old settings are
 * (dismissable, with Try again for the packages that failed); or, while some wait (offline, stopped),
 * what's left with Finish. [busy] while something runs.
 */
@Composable
internal fun UpdateReport(report: LinuxUpdateReport, busy: Boolean, onFinish: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier, onTryAgain: () -> Unit = {}) {
    val lines = reportLines(report)
    val done = report.finished && report.failed.isEmpty()
    val tone = if (done) Tone.Live else Tone.Caution
    val dismiss = stringResource(DesignR.string.common_dismiss)
    val retry = report.finished && report.failedPackages.isNotEmpty()
    StateSurface(tone, modifier, quietEnd = report.finished && !retry) {
        StateHeader(reportTitle(report), tone, icon = if (done) LocusIcons.Check else LocusIcons.Alert)
        lines.forEach { Text(it, Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting) }
        val top = Modifier.fillMaxWidth().padding(top = Spacing.lg)
        when {
            !report.finished -> MainButton(stringResource(R.string.workspace_linux_report_finish), onFinish, top, enabled = !busy)
            retry -> {
                val count = report.failedPackages.size
                val description = pluralStringResource(R.plurals.workspace_linux_report_try_again_description, count, count)
                JoinedButtons(
                    ButtonSpec(dismiss, onDismiss, enabled = !busy),
                    ButtonSpec(stringResource(R.string.workspace_linux_report_try_again), onTryAgain, Modifier.semantics { contentDescription = description }, enabled = !busy),
                    top,
                )
            }
            else -> TextButton(onClick = onDismiss, Modifier.align(Alignment.CenterHorizontally), enabled = !busy) { Text(dismiss) }
        }
    }
}

/** What an update did, a paragraph each. */
@Composable
private fun reportLines(report: LinuxUpdateReport): List<String> {
    // What didn't come back first: with it, this isn't a success to read past.
    return buildList {
        if (report.failed.isNotEmpty()) add(stringResource(R.string.workspace_linux_report_failed, report.failed.map { failure(it, report.to) }.joinToString(LIST_SEPARATOR)))
        if (!report.finished && report.pending.isNotEmpty()) add(stringResource(R.string.workspace_linux_report_pending, report.pending.joinToString(LIST_SEPARATOR)))
        add(stringResource(R.string.workspace_linux_report_kept))
        if (report.reinstalled.isNotEmpty()) add(stringResource(R.string.workspace_linux_report_back, report.reinstalled.joinToString(LIST_SEPARATOR)))
        if (report.backup != null && report.backedUp.isNotEmpty()) add(stringResource(R.string.workspace_linux_report_backup, paths(report.backedUp), report.backup.orEmpty()))
    }
}

@Composable
private fun reportTitle(report: LinuxUpdateReport): String {
    val lost = report.failed.size
    return when {
        !report.finished -> stringResource(R.string.workspace_linux_report_pending_title)
        report.isUpdate && lost > 0 -> pluralStringResource(R.plurals.workspace_linux_report_updated_missing, lost, lost, report.to)
        report.isUpdate -> stringResource(R.string.workspace_linux_report_updated_title, report.to)
        lost > 0 -> pluralStringResource(R.plurals.workspace_linux_report_reinstalled_missing, lost, lost)
        else -> stringResource(R.string.workspace_linux_report_reinstalled_title)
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
