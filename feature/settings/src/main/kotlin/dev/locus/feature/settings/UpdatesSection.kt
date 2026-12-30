package dev.locus.feature.settings

import dev.locus.core.markdown.isolatingCode
import dev.locus.core.markdown.directed
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.DateFormat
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.model.rememberMarkdownState
import dev.locus.core.data.updates.Release
import dev.locus.core.data.updates.UpdateAvailability
import dev.locus.core.data.updates.UpdateProblem
import dev.locus.core.data.updates.UpdateState
import dev.locus.core.designsystem.Banner
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ExpandableRow
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SettingsActionFor
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusPill
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.relativeTimeInSentence
import dev.locus.core.markdown.documentTypography
import dev.locus.core.model.SettingsDestination
import androidx.compose.ui.platform.LocalResources

/**
 * Settings → About & privacy → Updates (docs/design/updates.md): the opt-in daily check, Check now
 * (which works with it off), and the release in hand from "Update available" to the installer.
 */
internal fun LazyListScope.updatesSection(ui: UpdatesUiState, actions: UpdateActions) {
    val info = ui.info ?: return
    item { SectionLabel(stringResource(R.string.settings_updates_section), Modifier.setting(Setting.Updates), large = true) }
    item {
        val note = availabilityNote(LocalResources.current, info.availability)
        JoinedList {
            if (note != null) {
                piece { ListRow(availabilityTitle(info.availability), subtitle = note, titleMaxLines = 2, subtitleMaxLines = Int.MAX_VALUE, leading = { IconTile(LocusIcons.Info) }) }
            }
            if (info.availability == UpdateAvailability.Available) {
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_updates_check_title),
                        subtitle = stringResource(R.string.settings_updates_check_subtitle),
                        checked = info.enabled,
                        onCheckedChange = actions.setEnabled,
                        icon = LocusIcons.Globe,
                    )
                }
            }
            if (info.availability.canCheck) {
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_updates_beta_title),
                        subtitle = stringResource(R.string.settings_updates_beta_subtitle),
                        checked = info.beta,
                        onCheckedChange = actions.setBeta,
                        icon = LocusIcons.Sparkle,
                    )
                }
            }
            if (info.availability.canCheck) {
                piece {
                    val checking = ui.state == UpdateState.Checking
                    val busy = ui.state is UpdateState.Downloading || ui.state is UpdateState.Verifying || ui.state is UpdateState.Installing
                    val resources = LocalResources.current
                    ListRow(
                        title = stringResource(R.string.settings_updates_check_now),
                        subtitle = updateStatusLine(resources, info, ui.state, System.currentTimeMillis()) { t, n -> relativeTimeInSentence(resources, t, n) },
                        subtitleMaxLines = 2,
                        onClick = actions.checkNow,
                        enabled = !checking && !busy,
                        leading = { IconTile(LocusIcons.Regenerate) },
                        trailing = if (checking) ({ InlineSpinner(contentDescription = stringResource(R.string.settings_updates_checking_description)) }) else null,
                    )
                }
            }
        }
    }
    when (val s = ui.state) {
        is UpdateState.Available -> if (s.skipped) {
            item {
                SectionNote(stringResource(R.string.settings_updates_skipped_note, s.release.version), NotePadding)
                TextButton(onClick = actions.unskip, modifier = Modifier.heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.settings_updates_show_again, s.release.version)) }
            }
        } else {
            item { ReleaseCard(s.release, info.availability, ui.state, actions) }
        }
        is UpdateState.Downloading, is UpdateState.Verifying, is UpdateState.ReadyToInstall, is UpdateState.Installing ->
            item { ReleaseCard(releaseOf(s)!!, info.availability, s, actions) }
        is UpdateState.Failed -> item { ProblemBanner(s, actions) }
        else -> Unit
    }
}

/** What the Updates section can do; the view model's functions in the app, no-ops in previews. */
internal data class UpdateActions(
    val setEnabled: (Boolean) -> Unit = {},
    val setBeta: (Boolean) -> Unit = {},
    val checkNow: () -> Unit = {},
    val download: () -> Unit = {},
    val cancel: () -> Unit = {},
    val install: () -> Unit = {},
    val skip: (String) -> Unit = {},
    val unskip: () -> Unit = {},
    val dismiss: () -> Unit = {},
    val retry: () -> Unit = {},
)

internal fun UpdatesViewModel.actions() = UpdateActions(
    setEnabled = { setEnabled(it) },
    setBeta = { setBeta(it) },
    checkNow = { checkNow() },
    download = ::download,
    cancel = ::cancelDownload,
    install = ::install,
    skip = { skip(it) },
    unskip = { unskip() },
    dismiss = ::dismissProblem,
    retry = { retry() },
)

/** Re-checks "Install unknown apps" when the user comes back from Android's settings. */
@Composable
internal fun UpdatesResumeEffect(viewModel: UpdatesViewModel) {
    LifecycleResumeEffect(viewModel) {
        viewModel.onResume()
        onPauseOrDispose {}
    }
}

@Composable
private fun ReleaseCard(release: Release, availability: UpdateAvailability, state: UpdateState, actions: UpdateActions) {
    val uri = LocalUriHandler.current
    LocusCard(Modifier.padding(top = Spacing.sm), glow = MaterialTheme.colorScheme.primary) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            if (release.prerelease) {
                // A beta says so before anything else: the title, then a chip a glance can't miss.
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(stringResource(R.string.settings_updates_beta_available, release.version), Modifier.weight(1f, fill = false).semantics { heading() }, style = LocusType.cardTitle)
                    StatusPill(stringResource(R.string.settings_updates_beta_pill), Tone.Caution)
                }
                SupportingText(stringResource(R.string.settings_updates_beta_note))
            } else {
                Text(stringResource(R.string.settings_updates_available, release.version), Modifier.semantics { heading() }, style = LocusType.cardTitle)
            }
            // Only the date is set in mono; the words around it read as words.
            release.publishedAt?.take(10)?.let { date ->
                val released = stringResource(R.string.settings_updates_released, date)
                SupportingText(
                    buildAnnotatedString {
                        append(released)
                        // Only the date is set in mono.
                        val start = released.indexOf(date)
                        if (start >= 0) addStyle(SpanStyle(fontFamily = LocusType.mono.fontFamily), start, start + date.length)
                    },
                )
            }
            when (state) {
                is UpdateState.Downloading -> {
                    Meter(state.fraction, tone = Tone.Live, size = MeterSize.Medium, contentDescription = stringResource(R.string.settings_updates_progress_description))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SupportingText(downloadProgress(LocalResources.current, state.bytes, state.total), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
                        TextButton(onClick = actions.cancel) { Text(stringResource(R.string.settings_updates_cancel)) }
                    }
                }
                is UpdateState.Verifying -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    InlineSpinner()
                    SupportingText(stringResource(R.string.settings_updates_verifying), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                is UpdateState.ReadyToInstall -> {
                    SupportingText(stringResource(R.string.settings_updates_verified))
                    Button(onClick = actions.install, modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.settings_updates_install)) }
                }
                is UpdateState.Installing -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    InlineSpinner()
                    SupportingText(stringResource(R.string.settings_updates_installing), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                else -> {
                    if (availability == UpdateAvailability.DebugBuild) {
                        SupportingText(stringResource(R.string.settings_updates_debug_note))
                    }
                    // The main action is full width, like "Install update" in the same card.
                    if (availability == UpdateAvailability.Available) {
                        Button(onClick = actions.download, modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.settings_updates_download)) }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        TextButton(onClick = { actions.skip(release.version) }, modifier = Modifier.heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.settings_updates_skip)) }
                        TextButton(onClick = { uri.openUri(release.htmlUrl.ifBlank { RELEASES_PAGE }) }, modifier = Modifier.heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.settings_updates_release_page)) }
                    }
                }
            }
        }
    }
    val notes = withoutLeadingHeading(release.body?.trim().orEmpty())
    if (notes.isNotEmpty()) {
        JoinedList(Modifier.padding(top = Spacing.sm)) {
            piece {
                ExpandableRow(
                    title = stringResource(R.string.settings_updates_whats_new, release.version),
                    subtitle = stringResource(R.string.settings_updates_notes_subtitle),
                    icon = LocusIcons.Note,
                    startExpanded = true,
                    expandKey = release.version,
                    iconDescription = stringResource(R.string.settings_updates_notes_description),
                ) {
                    ReleaseNotes(notes)
                }
            }
        }
    }
}

/** The row that says where updates come from when this build doesn't install them itself. */
@Composable
private fun availabilityTitle(availability: UpdateAvailability): String = when (availability) {
    is UpdateAvailability.FromStore -> stringResource(R.string.settings_updates_by_store, availability.store)
    UpdateAvailability.DebugBuild -> stringResource(R.string.settings_updates_debug_title)
    UpdateAvailability.DisabledInBuild, UpdateAvailability.Available -> stringResource(R.string.settings_updates_by_app_store)
}

/** Release notes without their own first heading ("## What's new"): the row above already says it. */
internal fun withoutLeadingHeading(markdown: String): String {
    val first = markdown.lineSequence().firstOrNull() ?: return markdown
    val heading = first.trimStart()
    val repeats = heading.startsWith("#") && heading.trimStart('#').trim().lowercase().replace('’', '\'').startsWith("what's new")
    return if (repeats) markdown.substringAfter('\n', "").trimStart() else markdown
}

/** The release notes, rendered with the app's Markdown renderer at card size. */
@Composable
private fun ReleaseNotes(markdown: String) {
    val state = rememberMarkdownState(markdown, retainState = true, immediate = true)
    Markdown(state, typography = documentTypography(body = LocusType.rowSupporting, compact = true), components = remember { directed() }, annotator = remember { isolatingCode() }, modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm))
}

@Composable
private fun ProblemBanner(state: UpdateState.Failed, actions: UpdateActions) {
    val context = LocalContext.current
    val timeFormat = remember(context) { DateFormat.getTimeFormat(context) }
    val message = problemMessage(LocalResources.current, state.problem) { timeFormat.format(java.util.Date(it)) }
    val tone = when (state.problem) {
        UpdateProblem.InstallCancelled, is UpdateProblem.RateLimited, UpdateProblem.InstallNotAllowed,
        UpdateProblem.VerificationBlocked, UpdateProblem.VerificationNoNetwork, UpdateProblem.VerificationUnknown,
        UpdateProblem.InstallCancelledOrBlocked, UpdateProblem.InstallBlocked -> Tone.Caution
        else -> Tone.Critical
    }
    Banner(
        text = message,
        tone = tone,
        title = problemTitle(state.problem, state.release),
        modifier = Modifier.padding(top = Spacing.sm).semantics { liveRegion = LiveRegionMode.Polite },
        actionsBelow = true,
    ) {
        ProblemActions(state, message, actions)
    }
}

@Composable
private fun problemTitle(problem: UpdateProblem, release: Release?): String = when (problem) {
    UpdateProblem.SignatureMismatch -> stringResource(R.string.settings_updates_problem_signature)
    UpdateProblem.ChecksumMismatch -> stringResource(R.string.settings_updates_problem_checksum)
    UpdateProblem.InstallNotAllowed -> stringResource(R.string.settings_updates_problem_not_allowed)
    UpdateProblem.NoNetwork -> stringResource(R.string.settings_updates_problem_network)
    UpdateProblem.InstallCancelled -> stringResource(R.string.settings_updates_problem_cancelled)
    UpdateProblem.VerificationBlocked, UpdateProblem.InstallBlocked -> stringResource(R.string.settings_updates_problem_blocked)
    UpdateProblem.VerificationNoNetwork, UpdateProblem.VerificationUnknown -> stringResource(R.string.settings_updates_problem_unchecked)
    UpdateProblem.InstallCancelledOrBlocked -> stringResource(R.string.settings_updates_problem_cancelled_or_blocked)
    else -> if (release != null) stringResource(R.string.settings_updates_problem_update, release.version) else stringResource(R.string.settings_updates_problem_check)
}

/** Dismiss, then the problem's own next steps. */
@Composable
private fun ProblemActions(state: UpdateState.Failed, message: String, actions: UpdateActions) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val release = state.release
    val releasePage = @Composable {
        TextButton(onClick = { uri.openUri(release?.htmlUrl?.ifBlank { null } ?: RELEASES_PAGE) }) { Text(stringResource(R.string.settings_updates_release_page)) }
    }
    val guide = @Composable {
        TextButton(onClick = { uri.openUri(DEVELOPER_VERIFICATION_GUIDE) }) { Text(stringResource(R.string.settings_updates_google_guide)) }
    }
    val tryAgain = @Composable { TextButton(onClick = actions.retry) { Text(stringResource(R.string.settings_updates_try_again)) } }
    val installAgain = @Composable { TextButton(onClick = actions.install) { Text(stringResource(R.string.settings_updates_install_again)) } }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs, Alignment.End), modifier = Modifier.fillMaxWidth()) {
        TextButton(onClick = actions.dismiss) { Text(stringResource(R.string.settings_updates_dismiss)) }
        when (state.problem) {
            UpdateProblem.InstallNotAllowed -> TextButton(onClick = {
                // Android 8+'s per-app "Install unknown apps" page for Locus.
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }) { Text(stringResource(R.string.settings_updates_open_setting)) }
            UpdateProblem.SignatureMismatch -> SettingsActionFor(message, destination = SettingsDestination.Backup)
            UpdateProblem.InstallCancelled -> installAgain()
            UpdateProblem.NoNetwork, UpdateProblem.ChecksumMismatch, UpdateProblem.Storage, is UpdateProblem.Server, is UpdateProblem.InstallFailed,
            UpdateProblem.VerificationNoNetwork, UpdateProblem.VerificationUnknown -> tryAgain()
            is UpdateProblem.NoApkForDevice, UpdateProblem.NoChecksum, UpdateProblem.BadApk -> releasePage()
            UpdateProblem.VerificationBlocked -> {
                guide()
                releasePage()
            }
            UpdateProblem.InstallCancelledOrBlocked -> {
                guide()
                installAgain()
            }
            UpdateProblem.InstallBlocked -> {
                releasePage()
                tryAgain()
            }
            is UpdateProblem.RateLimited -> Unit
        }
    }
}
