package dev.locus.feature.settings

import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.markdown.isolatingCode
import dev.locus.core.markdown.directed
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.model.rememberMarkdownState
import dev.locus.core.data.updates.Release
import dev.locus.core.data.updates.UpdateAvailability
import dev.locus.core.data.updates.UpdateState
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ExpandableRow
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.markdown.documentTypography
import androidx.compose.ui.platform.LocalResources

/** The version there is. A beta says so before anything else, in amber as the surface, and what that means. */
@Composable
private fun ReleaseHeader(release: Release) {
    if (release.prerelease) {
        StateHeader(stringResource(R.string.settings_updates_beta_available, release.version), Tone.Caution, label = stringResource(R.string.settings_updates_beta_pill))
        SupportingText(stringResource(R.string.settings_updates_beta_note))
    } else {
        StateHeader(stringResource(R.string.settings_updates_available, release.version), Tone.Brand)
    }
}

@Composable
internal fun ReleaseCard(release: Release, availability: UpdateAvailability, state: UpdateState, actions: UpdateActions) = Column {
    StateSurface(if (release.prerelease) Tone.Caution else Tone.Brand, Modifier.padding(top = Spacing.sm)) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            ReleaseHeader(release)
            release.publishedAt?.take(DATE_LENGTH)?.let { ReleasedOn(it) }
            ReleaseControls(release, availability, state, actions)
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

/** "2026-10-28" of a full timestamp. */
private const val DATE_LENGTH = 10

@Composable
private fun ReleasedOn(date: String) {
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

/** What can be done with the release now, or how far it is: download, verify, install. */
@Composable
private fun ColumnScope.ReleaseControls(release: Release, availability: UpdateAvailability, state: UpdateState, actions: UpdateActions) {
    val uri = LocalUriHandler.current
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
            MainButton(stringResource(R.string.settings_updates_install), actions.install, Modifier.fillMaxWidth().padding(top = Spacing.sm))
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
                MainButton(stringResource(R.string.settings_updates_download), actions.download, Modifier.fillMaxWidth().padding(top = Spacing.sm))
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                TextButton(onClick = { actions.skip(release.version) }, modifier = Modifier.heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.settings_updates_skip)) }
                TextButton(onClick = { uri.openUri(release.htmlUrl.ifBlank { RELEASES_PAGE }) }, modifier = Modifier.heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.settings_updates_release_page)) }
            }
        }
    }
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
