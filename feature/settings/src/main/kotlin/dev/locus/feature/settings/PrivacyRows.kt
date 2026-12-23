package dev.locus.feature.settings

import dev.locus.core.ui.providerName
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ChipFlow
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.ApiFormat

// The rows of the privacy map (PrivacySettings.kt arranges them; docs/design/privacy-map.md).

/** A model provider: where its requests go, through which proxy, and what it's used for. */
@Composable
internal fun ProviderDestinationRow(p: ModelDestination, onClick: () -> Unit) {
    val onDevice = p.config.format == ApiFormat.ON_DEVICE
    val where = p.host ?: stringResource(R.string.settings_privacy_models_on_phone)
    val chips = buildList {
        if (onDevice) add(stringResource(R.string.settings_privacy_chip_stays) to Tone.Live)
        if (p.isDefault) add(stringResource(R.string.settings_privacy_chip_default) to Tone.Brand)
        if (p.helper) add(stringResource(R.string.settings_privacy_chip_helper) to Tone.Neutral)
        if (p.fallback) add(stringResource(R.string.settings_privacy_chip_backup) to Tone.Neutral)
    }
    ListRow(
        title = providerName(p.config.name),
        subtitle = listOfNotNull(
            p.proxy?.let { summaryJoin(where, stringResource(R.string.settings_privacy_models_proxy, it)) } ?: where,
            stringResource(R.string.settings_privacy_models_balance).takeIf { p.balance },
        ).plus(backupScopeLines(LocalResources.current, p.backupScopes, providerName(p.config.name))).joinToString("\n"),
        titleMaxLines = 2,
        subtitleMaxLines = Int.MAX_VALUE,
        onClick = onClick,
        leading = { ProviderBadge(p.config.name, p.config.baseUrl, onDevice, size = IconSize.tile) },
        meta = if (chips.isEmpty()) null else ({ ChipFlow { chips.forEach { (text, tone) -> LocusChip(text, tone = tone) } } }),
        trailing = { RowChevron() },
    )
}

/** The helper model, the AI reviewer (both only with a model to run on) and the models.dev list. */
@Composable
internal fun HelpersCard(map: PrivacyMap, nav: PrivacyNavigation) {
    val helpers = map.providers.isNotEmpty()
    CardGroup(Modifier.padding(top = Spacing.md)) {
        if (helpers) PrivacyRow(stringResource(R.string.settings_privacy_helper_title), helperText(map.helper), LocusIcons.Sparkle) { nav.page(SettingsPage.Extras) }
        if (helpers && map.reviewer) {
            GroupDivider(inset = Insets.iconRow)
            PrivacyRow(stringResource(R.string.settings_privacy_reviewer_title), stringResource(R.string.settings_privacy_reviewer_body), LocusIcons.Shield) {
                nav.page(SettingsPage.Permissions)
            }
        }
        if (map.catalog) {
            if (helpers) GroupDivider(inset = Insets.iconRow)
            PrivacyRow(stringResource(R.string.settings_privacy_catalog_title), stringResource(R.string.settings_privacy_catalog_body), LocusIcons.Library) {
                nav.page(SettingsPage.Models)
            }
        }
    }
}

@Composable
internal fun helperText(helper: HelperDestination): String = when (helper) {
    is HelperDestination.Provider -> if (helper.host == null) {
        stringResource(R.string.settings_privacy_helper_phone, providerName(helper.name))
    } else {
        stringResource(R.string.settings_privacy_helper_provider, providerName(helper.name), helper.host)
    }
    HelperDestination.Automatic -> stringResource(R.string.settings_privacy_helper_automatic)
    HelperDestination.ChatModel -> stringResource(R.string.settings_privacy_helper_chat)
}

@Composable
internal fun channelWhat(c: ChannelDestination): String = when {
    c.integration.id == Integrations.email.id -> stringResource(R.string.settings_privacy_channels_mailbox)
    c.remote -> stringResource(R.string.settings_privacy_channels_remote)
    c.approvals -> stringResource(R.string.settings_privacy_channels_approvals)
    else -> stringResource(R.string.settings_privacy_channels_notifications)
}

@Composable
internal fun updatesText(updates: UpdatesDestination): String {
    val host = hostOf(dev.locus.core.data.updates.ReleaseSource.LATEST_URL).orEmpty()
    return when (updates) {
        UpdatesDestination.Daily -> stringResource(R.string.settings_privacy_updates_daily, host)
        UpdatesDestination.Manual -> stringResource(R.string.settings_privacy_updates_manual, host)
        UpdatesDestination.Off -> stringResource(R.string.settings_privacy_updates_off, host)
        UpdatesDestination.NotInBuild -> stringResource(R.string.settings_privacy_updates_not_in_build)
        UpdatesDestination.Store -> stringResource(R.string.settings_privacy_updates_store)
        UpdatesDestination.PlayInApp -> stringResource(R.string.settings_privacy_updates_play)
    }
}

/** A row of the map: read in full (it wraps instead of being cut), and opens the control that changes it. */
@Composable
internal fun PrivacyRow(title: String, body: String, icon: ImageVector, onClick: (() -> Unit)? = null) =
    PrivacyRow(title, body, leading = { IconTile(icon) }, onClick = onClick)

@Composable
internal fun PrivacyRow(title: String, body: String, leading: @Composable () -> Unit, onClick: (() -> Unit)? = null) {
    ListRow(
        title = title,
        subtitle = body,
        titleMaxLines = 2,
        subtitleMaxLines = Int.MAX_VALUE,
        onClick = onClick,
        leading = leading,
        trailing = if (onClick != null) ({ RowChevron() }) else null,
    )
}
