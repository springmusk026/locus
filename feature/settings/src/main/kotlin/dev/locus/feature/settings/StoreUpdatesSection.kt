package dev.locus.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.updates.StoreRestart
import dev.locus.core.data.updates.StoreUpdateState
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone

/** Google Play's address for Locus; Play's own app opens it when it's there. */
internal const val PLAY_LISTING = "https://play.google.com/store/apps/details?id=dev.locus"

/**
 * Settings → About & privacy → Updates in the Play build installed from Play (docs/design/updates.md,
 * "Play build"): Play checks, downloads and installs; Locus only says where it stands and restarts
 * when the user says so, never in the middle of an agent task.
 */
internal fun LazyListScope.storeUpdatesSection(ui: StoreUpdatesUi, actions: StoreUpdateActions) {
    item { SectionLabel(stringResource(R.string.settings_updates_section), Modifier.setting(Setting.Updates), large = true) }
    item {
        JoinedList {
            piece {
                ListRow(
                    stringResource(R.string.settings_updates_by_store, STORE_NAME),
                    subtitle = stringResource(R.string.settings_updates_store_note),
                    titleMaxLines = 2,
                    subtitleMaxLines = Int.MAX_VALUE,
                    leading = { IconTile(LocusIcons.Info) },
                )
            }
            piece {
                val checking = ui.state == StoreUpdateState.Checking
                ListRow(
                    title = stringResource(R.string.settings_updates_store_check),
                    subtitle = storeStatusLine(LocalResources.current, ui),
                    subtitleMaxLines = 2,
                    onClick = actions.check,
                    enabled = !checking,
                    leading = { IconTile(LocusIcons.Regenerate) },
                    trailing = if (checking) ({ InlineSpinner(contentDescription = stringResource(R.string.settings_updates_checking_description)) }) else null,
                )
            }
        }
    }
    when (val s = ui.state) {
        is StoreUpdateState.Available, StoreUpdateState.Pending, is StoreUpdateState.Downloading, StoreUpdateState.Downloaded, StoreUpdateState.Installing, StoreUpdateState.Stalled ->
            item { StoreUpdateCard(ui, actions) }
        is StoreUpdateState.Failed -> item {
            Banner(
                text = storeProblemMessage(LocalResources.current, s.problem),
                tone = Tone.Caution,
                title = stringResource(R.string.settings_updates_store_problem_title),
                modifier = Modifier.padding(top = Spacing.sm).semantics { liveRegion = LiveRegionMode.Polite },
                actionsBelow = true,
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs, Alignment.End), modifier = Modifier.fillMaxWidth()) {
                    TextButton(onClick = actions.dismiss) { Text(stringResource(R.string.settings_updates_dismiss)) }
                    TextButton(onClick = actions.check) { Text(stringResource(R.string.settings_updates_try_again)) }
                }
            }
        }
        else -> Unit
    }
}

@Composable
private fun StoreUpdateCard(ui: StoreUpdatesUi, actions: StoreUpdateActions) {
    val urgent = (ui.state as? StoreUpdateState.Available)?.urgent == true
    LocusCard(Modifier.padding(top = Spacing.sm), glow = if (urgent) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Text(stringResource(cardTitle(ui.state)), Modifier.semantics { heading() }, style = LocusType.cardTitle)
            when (val s = ui.state) {
                is StoreUpdateState.Available -> AvailableControls(s, ui, actions)
                StoreUpdateState.Pending -> Waiting(stringResource(R.string.settings_updates_store_pending))
                is StoreUpdateState.Downloading -> {
                    Meter(s.fraction, tone = Tone.Live, size = MeterSize.Medium, contentDescription = stringResource(R.string.settings_updates_progress_description))
                    SupportingText(
                        downloadProgress(LocalResources.current, s.bytes, s.total),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                StoreUpdateState.Downloaded -> RestartControls(ui, actions)
                StoreUpdateState.Stalled -> StalledControls(ui, actions)
                else -> Waiting(stringResource(R.string.settings_updates_store_installing))
            }
        }
    }
}

/** An update Play has: its note (urgent, full-screen only, or the usual), Update, and Play's listing. */
@Composable
private fun AvailableControls(s: StoreUpdateState.Available, ui: StoreUpdatesUi, actions: StoreUpdateActions) {
    val uri = LocalUriHandler.current
    val urgent = s.urgent
    // Only Play's full-screen flow: it restarts Locus, so it waits for a running task.
    val fullScreenOnly = !s.flexibleAllowed && s.immediateAllowed
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        when {
            urgent -> Banner(text = stringResource(if (ui.busy) R.string.settings_updates_store_urgent_busy else R.string.settings_updates_store_urgent), tone = Tone.Critical)
            fullScreenOnly -> SupportingText(stringResource(if (ui.busy) R.string.settings_updates_store_immediate_busy else R.string.settings_updates_store_immediate_note))
            else -> SupportingText(stringResource(R.string.settings_updates_store_available_note))
        }
        Button(
            onClick = actions.update,
            enabled = s.flexibleAllowed || (fullScreenOnly && !ui.busy),
            modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget),
        ) {
            Text(stringResource(R.string.settings_updates_store_update))
        }
        TextButton(onClick = { uri.openUri(PLAY_LISTING) }, modifier = Modifier.heightIn(min = Sizes.touchTarget)) {
            Text(stringResource(R.string.settings_updates_store_whats_new))
        }
    }
}

/** Play's full-screen update stopped part way: Resume, which restarts Locus, so not under a running task. */
@Composable
private fun StalledControls(ui: StoreUpdatesUi, actions: StoreUpdateActions) {
    SupportingText(stringResource(if (ui.busy) R.string.settings_updates_store_immediate_busy else R.string.settings_updates_store_stalled_note))
    Button(onClick = actions.update, enabled = !ui.busy, modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)) {
        Text(stringResource(R.string.settings_updates_store_resume))
    }
}

private fun cardTitle(state: StoreUpdateState): Int = when (state) {
    StoreUpdateState.Pending, is StoreUpdateState.Downloading -> R.string.settings_updates_store_downloading_title
    StoreUpdateState.Downloaded -> R.string.settings_updates_store_ready_title
    StoreUpdateState.Installing -> R.string.settings_updates_store_installing_title
    StoreUpdateState.Stalled -> R.string.settings_updates_store_stalled_title
    else -> R.string.settings_updates_store_available_title
}

/** Restart now, or once the running task ends; and the way back out of a waiting or imminent restart. */
@Composable
private fun RestartControls(ui: StoreUpdatesUi, actions: StoreUpdateActions) {
    when (ui.restart) {
        StoreRestart.None -> {
            SupportingText(stringResource(if (ui.busy) R.string.settings_updates_store_ready_busy else R.string.settings_updates_store_ready_note))
            Button(onClick = actions.restart, modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)) {
                Text(stringResource(if (ui.busy) R.string.settings_updates_store_restart_after_task else R.string.settings_updates_store_restart))
            }
        }
        StoreRestart.WaitingForTask, StoreRestart.Restarting -> {
            Waiting(stringResource(if (ui.restart == StoreRestart.Restarting) R.string.settings_updates_store_restarting else R.string.settings_updates_store_waiting_note))
            TextButton(onClick = actions.cancelRestart, modifier = Modifier.heightIn(min = Sizes.touchTarget)) {
                Text(stringResource(R.string.settings_updates_store_not_now))
            }
        }
    }
}

@Composable
private fun Waiting(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        InlineSpinner()
        SupportingText(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

/** The store's name as Locus shows it; a brand, so the same in every language. */
private const val STORE_NAME = "Google Play"

/**
 * The app-wide "Update ready" notice in the Play build: Restart, or "Restart when your task finishes"
 * while an agent task runs ([busy]). Not now keeps it away until Locus starts again; About still offers it.
 */
@Composable
fun StoreUpdateReadySheet(busy: Boolean, onRestart: () -> Unit, onNotNow: () -> Unit) {
    dev.locus.core.designsystem.ConfirmSheet(
        title = stringResource(R.string.settings_update_notice_ready_title),
        confirmLabel = stringResource(if (busy) R.string.settings_update_notice_restart_after_task else R.string.settings_update_notice_restart),
        onConfirm = onRestart,
        onDismiss = onNotNow,
        message = stringResource(if (busy) R.string.settings_update_notice_ready_busy else R.string.settings_update_notice_ready_message),
        dismissLabel = stringResource(R.string.settings_updates_store_not_now),
    )
}

/** The task a restart waited for has ended with Locus on screen: it restarts in a moment unless Not now. */
@Composable
fun StoreUpdateRestartingSheet(onRestartNow: () -> Unit, onNotNow: () -> Unit) {
    dev.locus.core.designsystem.ConfirmSheet(
        title = stringResource(R.string.settings_update_notice_restarting_title),
        confirmLabel = stringResource(R.string.settings_updates_store_restart),
        onConfirm = onRestartNow,
        onDismiss = onNotNow,
        message = stringResource(R.string.settings_update_notice_restarting_message),
        dismissLabel = stringResource(R.string.settings_updates_store_not_now),
    )
}
