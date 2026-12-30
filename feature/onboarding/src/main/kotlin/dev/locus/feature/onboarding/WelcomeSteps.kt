package dev.locus.feature.onboarding

import androidx.compose.material3.Icon
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.fill
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RadioRow
import dev.locus.core.designsystem.RowCheckbox
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.checkChoice
import dev.locus.core.designsystem.windowIsShort

@Composable
internal fun IntroStep() {
    StepHeading(stringResource(R.string.onboarding_intro_title), stringResource(R.string.onboarding_intro_body))
    JoinedList {
        piece { Fact(LocusIcons.Phone, stringResource(R.string.onboarding_intro_local_title), stringResource(R.string.onboarding_intro_local_body)) }
        piece { Fact(LocusIcons.Key, stringResource(R.string.onboarding_intro_keys_title), stringResource(R.string.onboarding_intro_keys_body)) }
        piece { Fact(LocusIcons.Shield, stringResource(R.string.onboarding_intro_control_title), stringResource(R.string.onboarding_intro_control_body)) }
    }
    SupportingText(stringResource(R.string.onboarding_intro_footer), Modifier.padding(horizontal = Spacing.sm), style = LocusType.rowSupporting)
}

/** What leaves the phone, and how much the agent may do on its own. The consent stands by the button ([Agreement]). */
@Composable
internal fun PrivacyStep(viewModel: OnboardingViewModel) {
    StepHeading(stringResource(R.string.onboarding_privacy_title), stringResource(R.string.onboarding_privacy_body))
    val updateCheck by viewModel.updateCheck.collectAsStateWithLifecycle()
    JoinedList {
        piece { Fact(LocusIcons.Send, stringResource(R.string.onboarding_privacy_provider_title), stringResource(R.string.onboarding_privacy_provider_body)) }
        piece { Fact(LocusIcons.Key, stringResource(R.string.onboarding_privacy_keys_title), stringResource(R.string.onboarding_privacy_keys_body)) }
        piece { Fact(LocusIcons.Globe, stringResource(R.string.onboarding_privacy_network_title), stringResource(R.string.onboarding_privacy_network_body)) }
    }
    // The one request Locus would make on its own, so it's asked here, off by default (docs/design/updates.md).
    if (viewModel.offerUpdateCheck) {
        JoinedList {
            piece {
                SwitchRow(
                    title = stringResource(R.string.onboarding_privacy_updates_title),
                    subtitle = stringResource(R.string.onboarding_privacy_updates_body),
                    checked = updateCheck,
                    onCheckedChange = viewModel::setUpdateCheck,
                )
            }
        }
    }
    if (!consentIsPinned()) Agreement(viewModel)
}

/** The consent stays in view above the button; where the window is short or the text large, it ends the page instead. */
@Composable
internal fun consentIsPinned(): Boolean = !windowIsShort() && LocalDensity.current.fontScale < LARGE_FONT

/**
 * What the person agrees to, as one piece: how much the agent may do on its own, with the others behind Change, and the
 * consent that names it. Never ticked for them: its whole piece is the checkbox, so TalkBack reads it with its state, once.
 */
@Composable
internal fun Agreement(viewModel: OnboardingViewModel) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    val profile = viewModel.shownProfile
    JoinedList {
        piece(color = { Tone.Brand.fill() }) {
            ListRow(
                stringResource(profile?.titleRes ?: R.string.onboarding_profile_keep_title),
                subtitle = stringResource(if (viewModel.replacesCustom) R.string.onboarding_profile_replaces else profile?.shortRes ?: R.string.onboarding_profile_keep_summary),
                subtitleMaxLines = Int.MAX_VALUE, titleMaxLines = 2, strong = true,
                leading = { Icon(LocusIcons.Shield, contentDescription = stringResource(R.string.onboarding_privacy_approvals_label)) },
                trailing = { TextButton(onClick = { choosing = true }) { Text(stringResource(R.string.onboarding_provider_change)) } },
            )
        }
        piece { Consent(viewModel.consent, viewModel::agree) }
    }
    SheetWhen(choosing) { 
        ProfileSheet(
            profile, canKeep = viewModel.customPermissions, replaces = viewModel.replacesCustom,
            onKeep = viewModel::keepCurrentPermissions, onPick = viewModel::pickProfile, onDismiss = { choosing = false },
        )
    }
}

@Composable
private fun Consent(checked: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.checkChoice(checked, onCheckedChange = onChange).padding(start = Spacing.sm, end = Spacing.lg, top = Spacing.sm, bottom = Spacing.sm),
    verticalAlignment = Alignment.CenterVertically,
) {
    RowCheckbox(checked)
    Text(stringResource(R.string.onboarding_privacy_consent), Modifier.padding(start = Spacing.xs), style = LocusType.rowSupporting)
}

/** The profiles in full, and what Allow, Ask and Deny mean. */
@Composable
private fun ProfileSheet(shown: PermissionProfile?, canKeep: Boolean, replaces: Boolean, onKeep: () -> Unit, onPick: (PermissionProfile) -> Unit, onDismiss: () -> Unit) = LocusSheet(
    title = stringResource(R.string.onboarding_privacy_profile_sheet),
    subtitle = stringResource(R.string.onboarding_privacy_profile_note),
    onDismiss = onDismiss,
    action = stringResource(R.string.onboarding_identity_editor_done),
    onAction = onDismiss,
) {
    // One radio group: TalkBack says "1 of 4".
    JoinedList(Modifier.selectableGroup()) {
        // Setup run again over permissions tuned by hand: keeping them comes first, and is what's selected (#552).
        if (canKeep) {
            piece { Profile(R.string.onboarding_profile_keep_title, R.string.onboarding_profile_keep_summary, shown == null, onKeep) }
        }
        PermissionProfile.entries.forEach { p ->
            piece { Profile(p.titleRes, p.summaryRes, shown == p) { onPick(p) } }
        }
    }
    if (replaces) WrappingStatusLine(stringResource(R.string.onboarding_profile_replaces), Tone.Caution, maxLines = Int.MAX_VALUE)
    SectionLabel(stringResource(R.string.onboarding_privacy_legend_label))
    JoinedList {
        piece { Fact(LocusIcons.Check, stringResource(R.string.onboarding_privacy_allow_title), stringResource(R.string.onboarding_privacy_allow_body)) }
        piece { Fact(LocusIcons.Shield, stringResource(R.string.onboarding_privacy_ask_title), stringResource(R.string.onboarding_privacy_ask_body)) }
        piece { Fact(LocusIcons.Close, stringResource(R.string.onboarding_privacy_deny_title), stringResource(R.string.onboarding_privacy_deny_body)) }
    }
}

@Composable
private fun Profile(title: Int, summary: Int, selected: Boolean, onSelect: () -> Unit) =
    RadioRow(stringResource(title), selected, onSelect, subtitle = stringResource(summary), subtitleMaxLines = Int.MAX_VALUE, titleMaxLines = Int.MAX_VALUE)

/** From here on the shared parts stack instead of standing side by side. */
internal const val LARGE_FONT = 1.5f
