package dev.locus.feature.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.destinationPath
import dev.locus.core.designsystem.DestinationLink
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.RowChevron

/** Version, updates, the way into the privacy map (what leaves the phone), the app lock, Diagnostics, and a way back into setup. */
@Composable
internal fun AboutSettings(
    onBack: () -> Unit,
    onRunSetup: () -> Unit,
    onOpenDiagnostics: () -> Unit = {},
    onOpenActivity: () -> Unit = {},
    /** Opens Where your data goes, the privacy map (docs/design/privacy-map.md). */
    onOpenPrivacy: () -> Unit = {},
    updatesViewModel: UpdatesViewModel = hiltViewModel(),
    /** Lock Locus (docs/design/app-lock.md); null leaves the section out. */
    lock: AppLockSectionState? = null,
    lockActions: AppLockSectionActions = AppLockSectionActions(),
    /** The privacy policy page (`-Plocus.privacyUrl`); empty leaves the row out. */
    privacyUrl: String = "",
) {
    val uriHandler = LocalUriHandler.current
    val version = appVersion()
    val updates by updatesViewModel.uiState.collectAsStateWithLifecycle()
    val updateActions = remember(updatesViewModel) { updatesViewModel.actions() }
    val storeActions = remember(updatesViewModel) { updatesViewModel.storeActions() }
    UpdatesResumeEffect(updatesViewModel)
    SettingsPageScaffold(stringResource(R.string.settings_about_title), onBack) {
        // First, so "Update available" (and the notification that opens this page) is in view.
        // Installed from Play in the Play build: Play's own updates instead (docs/design/updates.md, "Play build").
        val store = updates.store
        if (store != null) storeUpdatesSection(store, storeActions) else updatesSection(updates, updateActions)

        item { JoinedList(Modifier.padding(top = Spacing.lg)) { piece { TelegramChannelRow() } } }

        item { SectionLabel(stringResource(R.string.settings_about_leaves_section), large = true) }
        item {
            JoinedList {
                piece {
                    ListRow(
                        title = stringResource(R.string.settings_about_privacy_map_title),
                        modifier = Modifier.setting(Setting.PrivacyMap),
                        subtitle = stringResource(R.string.settings_about_privacy_map_subtitle),
                        titleMaxLines = 2,
                        subtitleMaxLines = Int.MAX_VALUE,
                        onClick = onOpenPrivacy,
                        leading = { IconTile(LocusIcons.Shield) },
                        trailing = { RowChevron() },
                    )
                }
                privacyPolicyLink(privacyUrl)?.let { link ->
                    piece {
                        ListRow(
                            title = stringResource(R.string.settings_about_privacy_policy_title),
                            modifier = Modifier.setting(Setting.PrivacyPolicy),
                            subtitle = stringResource(R.string.settings_about_privacy_policy_subtitle),
                            subtitleMaxLines = 2,
                            onClick = { uriHandler.openUri(link) },
                            leading = { IconTile(LocusIcons.Note) },
                            trailing = { androidx.compose.material3.Icon(LocusIcons.OpenExternal, contentDescription = null) },
                        )
                    }
                }
            }
        }
        item { DestinationLink(destinationPath(stringResource(R.string.settings_about_activity_name)), onNavigate = onOpenActivity, modifier = NotePadding.padding(start = Spacing.sm), hint = stringResource(R.string.settings_about_activity_hint)) }

        // Who can see what's on the phone: Lock Locus and locked chats.
        if (lock != null) appLockSection(lock, lockActions)

        item { SectionLabel(stringResource(R.string.settings_about_reliability_section), large = true) }
        item {
            JoinedList {
                piece {
                    ListRow(
                        title = stringResource(R.string.settings_diagnostics_title),
                        subtitle = stringResource(R.string.settings_about_diagnostics_subtitle),
                        subtitleMaxLines = 2,
                        onClick = onOpenDiagnostics,
                        leading = { IconTile(LocusIcons.Tool) },
                        trailing = { RowChevron() },
                    )
                }
            }
        }

        item { SectionLabel(stringResource(R.string.settings_about_setup_section), large = true) }
        item {
            JoinedList {
                piece {
                    ListRow(
                        title = stringResource(R.string.settings_about_setup_title),
                        modifier = Modifier.setting(Setting.RunSetup),
                        subtitle = stringResource(R.string.settings_about_setup_subtitle),
                        onClick = onRunSetup,
                        leading = { IconTile(LocusIcons.Play) },
                        trailing = { RowChevron() },
                    )
                }
            }
        }

        item { SectionLabel(stringResource(R.string.settings_about_section), Modifier.setting(Setting.Version), large = true) }
        item {
            JoinedList {
                piece {
                    ListRow(
                        title = stringResource(R.string.settings_about_app_title),
                        subtitle = stringResource(R.string.settings_about_app_subtitle),
                        leading = { IconTile(LocusIcons.Info) },
                        trailing = { if (version != null) SupportingText(version, style = LocusType.mono) },
                    )
                }
            }
        }
    }
}

/** Locus's own channel, in Telegram or the browser; nothing of it is loaded before the tap. The user's own bot is under Integrations. */
@Composable
internal fun TelegramChannelRow() {
    val uriHandler = LocalUriHandler.current
    ListRow(
        title = stringResource(R.string.settings_about_telegram_title),
        modifier = Modifier.setting(Setting.TelegramChannel),
        subtitle = stringResource(R.string.settings_about_telegram_subtitle),
        titleMaxLines = 2,
        subtitleMaxLines = 2,
        onClick = { uriHandler.openUri(TELEGRAM_CHANNEL) },
        leading = { IconTile(LocusIcons.Chats) },
        trailing = { androidx.compose.material3.Icon(LocusIcons.OpenExternal, contentDescription = null) },
    )
}

internal const val TELEGRAM_CHANNEL = "https://t.me/LocusAIAgent"

/** The privacy policy row's address: the build's `locus.privacyUrl` when it's an https address; null leaves the row out. */
internal fun privacyPolicyLink(url: String): String? = url.trim().takeIf { it.startsWith("https://") && it.length > "https://".length }
