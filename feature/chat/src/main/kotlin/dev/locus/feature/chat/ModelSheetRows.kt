package dev.locus.feature.chat

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.locus.core.data.repository.ModelList
import dev.locus.core.designsystem.ChatGlyphs
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.labelRes
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ModelLogo
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Stroke
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.llm.ModelCapabilities
import dev.locus.core.llm.Support
import dev.locus.core.model.SettingsDestination
import dev.locus.core.ui.providerName

/**
 * What a model row offers on a long press (docs/design/model-picker.md, "Rows"): favourite it, see its details, and
 * make its provider the one new chats start on (only on a provider's default model, and only where that's offered).
 */
internal class ModelRowMenu(
    val onToggleFavorite: (PickerRow) -> Unit,
    val onDetails: (PickerRow) -> Unit,
    /** Null where new chats' default can't be set from here. */
    val onMakeDefault: ((PickerRow) -> Unit)? = null,
    /** The provider new chats start on now. */
    val defaultProviderId: String? = null,
)

/** One entry of a model row's long-press menu. */
internal enum class ModelRowAction { Favourite, Unfavourite, Details, MakeDefault }

/**
 * What [row]'s long press offers. Make default for new chats is there only on a provider's default model (new chats
 * start on a provider's default, so that's the model they'd get), when that provider isn't already new chats' one,
 * and where it can be set ([canSetDefault]). Pure.
 */
internal fun modelRowActions(row: PickerRow, defaultProviderId: String?, canSetDefault: Boolean): List<ModelRowAction> = listOfNotNull(
    if (row.favorite) ModelRowAction.Unfavourite else ModelRowAction.Favourite,
    ModelRowAction.Details,
    ModelRowAction.MakeDefault.takeIf { canSetDefault && row.isDefault && !row.outside && row.ref.providerId != defaultProviderId },
)

/**
 * The model the chat is on, pinned under the sheet's title: its logo, name and provider, its context window, and
 * the chat's thinking effort where the provider has one ([onEffort] opens the composer's own thinking sheet).
 */
@Composable
internal fun CurrentModelCard(row: PickerRow, controls: ChatControls, home: Boolean, onEffort: (() -> Unit)?) {
    val resources = LocalResources.current
    val where = stringResource(if (home) R.string.chat_modelsheet_current_next else R.string.chat_modelsheet_in_use)
    // From 150% font the thinking chip goes under the name, so neither the name nor the chip is cut.
    val large = LocalDensity.current.fontScale >= LARGE_FONT
    val effort: (@Composable () -> Unit)? = onEffort?.let { open -> { EffortChip(controls, open) } }
    LocusCard(contentPadding = PaddingValues(0.dp)) {
        ListRow(
            title = row.title,
            subtitle = listOf(where, resources.providerName(row.providerName)).joinToString(" · "),
            titleMaxLines = 2,
            subtitleMaxLines = 2,
            leading = { ModelLogo(row.id, size = IconSize.tileSmall) },
            meta = effort?.takeIf { large },
            trailing = {
                row.caps.contextWindow?.let { ContextLabel(it) }
                if (!large) effort?.invoke()
            },
        )
    }
}

/** The chat's thinking effort as a chip that opens the composer's thinking sheet. */
@Composable
private fun EffortChip(controls: ChatControls, onClick: () -> Unit) {
    val effort = stringResource(controls.effort.labelRes)
    LocusChip(
        effort,
        icon = ChatGlyphs.Thought,
        tone = if (controls.effortOverridden) Tone.Brand else Tone.Neutral,
        onClick = onClick,
        contentDescription = stringResource(R.string.chat_composer_thinking, effort),
    )
}

/** The font scale from which the pinned row's chip moves under its name. */
private const val LARGE_FONT = 1.5f

/** A context window in the row's trailing column: "1M" in mono, read as "1M context window". */
@Composable
private fun ContextLabel(tokens: Int) {
    val label = contextLabel(tokens)
    val description = stringResource(R.string.chat_modelsheet_context_cd, label)
    SupportingText(label, Modifier.clearAndSetSemantics { contentDescription = description }, style = LocusType.mono, maxLines = 1)
}

/**
 * One model: logo, name and, only when it says something, one quiet line (its provider when the name alone is
 * ambiguous, Default, an on-device file's details, why it can't serve this chat). The trailing column holds only
 * exceptions (no tools, no vision), the context window in mono, and the check on the picked row, which is also
 * outlined in the accent. Long press opens [menu].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PickerModelRow(
    row: PickerRow,
    showProvider: Boolean,
    onPick: () -> Unit,
    menu: ModelRowMenu,
    @StringRes inUseRes: Int = R.string.chat_modelsheet_in_use,
    /** A row from outside "your models" ([PickerRow.outside]): its trailing button adds it. */
    onAdd: () -> Unit = {},
) {
    val resources = LocalResources.current
    val inUse = stringResource(inUseRes)
    var open by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val optionsLabel = stringResource(R.string.chat_modelsheet_options, row.title)
    val subtitle = rowLine(resources, row, showProvider)
    val outline = if (row.selected) Modifier.border(Stroke.regular, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.medium) else Modifier
    Box {
        ListRow(
            title = row.title,
            subtitle = subtitle,
            titleMaxLines = 2,
            subtitleMaxLines = 2,
            enabled = row.pickable,
            modifier = outline
                .combinedClickable(
                    enabled = row.pickable,
                    onClick = onPick,
                    onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); open = true },
                    onLongClickLabel = optionsLabel,
                )
                .semantics {
                    selected = row.selected
                    if (row.selected) stateDescription = inUse
                    onLongClick(label = optionsLabel) { open = true; true }
                },
            leading = { ModelLogo(row.id, size = IconSize.tileSmall) },
            trailing = { ModelRowTrailing(row, onAdd) },
        )
        ModelRowMenuItems(row, open, menu, onClose = { open = false })
    }
}

/** The row's quiet line, or null for a plain one-line row. */
private fun rowLine(resources: Resources, row: PickerRow, showProvider: Boolean): String? = listOfNotNull(
    resources.providerName(row.providerName).takeIf { showProvider },
    resources.getString(R.string.chat_modelsheet_default).takeIf { row.isDefault },
    // An on-device file's quantisation and size; hosted models have none (their id is in Details).
    row.detail,
    resources.getString(R.string.chat_modelsheet_in_use_unlisted).takeIf { row.inUseOnly },
    resources.getString(R.string.chat_modelsheet_unlisted).takeIf { row.unlisted },
    resources.getString(R.string.chat_compare_chat_chip).takeIf { row.chatModel },
    cantUseLabel(resources, row.fit),
    // Unknown never disqualifies a model, but the sheet says what couldn't be checked for this chat.
    unconfirmedLabel(resources, row.fit),
).joinToString(" · ").ifEmpty { null }

/** Exceptions only: no tools, no vision; then the window, and the check or Add. */
@Composable
private fun ModelRowTrailing(row: PickerRow, onAdd: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    if (row.caps.tools == Support.NO) {
        Icon(LocusIcons.ToolOff, stringResource(R.string.chat_modelsheet_no_tools), Modifier.size(IconSize.small), tint = muted)
    }
    if (row.caps.vision == Support.NO) {
        Icon(LocusIcons.EyeOff, stringResource(R.string.chat_modelsheet_no_vision), Modifier.size(IconSize.small), tint = muted)
    }
    row.caps.contextWindow?.let { ContextLabel(it) }
    when {
        row.outside -> IconButton(onClick = onAdd) {
            Icon(
                LocusIcons.Add,
                contentDescription = stringResource(R.string.chat_modelsheet_add_to_yours, row.title),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(IconSize.medium),
            )
        }
        // The row says it's selected to TalkBack; the check is for the eye.
        row.selected -> Icon(LocusIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(IconSize.medium))
    }
}

@Composable
private fun ModelRowMenuItems(row: PickerRow, open: Boolean, menu: ModelRowMenu, onClose: () -> Unit) {
    DropdownMenu(expanded = open, onDismissRequest = onClose) {
        modelRowActions(row, menu.defaultProviderId, canSetDefault = menu.onMakeDefault != null).forEach { action ->
            val (label, icon) = when (action) {
                ModelRowAction.Favourite -> R.string.chat_modelsheet_menu_favourite to LocusIcons.Star
                ModelRowAction.Unfavourite -> R.string.chat_modelsheet_menu_unfavourite to LocusIcons.StarFilled
                ModelRowAction.Details -> R.string.chat_modelsheet_menu_details to LocusIcons.Info
                ModelRowAction.MakeDefault -> R.string.chat_modelsheet_menu_make_default to LocusIcons.Home
            }
            DropdownMenuItem(
                text = { Text(stringResource(label)) },
                leadingIcon = { Icon(icon, null) },
                onClick = {
                    onClose()
                    when (action) {
                        ModelRowAction.Favourite, ModelRowAction.Unfavourite -> menu.onToggleFavorite(row)
                        ModelRowAction.Details -> menu.onDetails(row)
                        ModelRowAction.MakeDefault -> menu.onMakeDefault?.invoke(row)
                    }
                },
            )
        }
    }
}

/**
 * A provider's group: header (badge, name, how many models it lists, chevron), then, while open, its rows and the
 * list's state.
 */
@Composable
internal fun ProviderCard(
    section: PickerSection,
    provider: ChatProvider,
    open: Boolean,
    canCollapse: Boolean,
    onToggle: () -> Unit,
    row: @Composable (PickerRow) -> Unit,
    searching: Boolean = false,
    onRetry: () -> Unit = {},
) {
    val hideShowLabel = stringResource(if (open) R.string.chat_modelsheet_hide else R.string.chat_modelsheet_show)
    val expandedLabel = stringResource(if (open) R.string.chat_modelsheet_expanded else R.string.chat_modelsheet_collapsed)
    val count = providerCount(LocalResources.current, section)
    LocusCard(Modifier.padding(bottom = Spacing.sm), contentPadding = PaddingValues(0.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .then(
                    if (canCollapse) {
                        Modifier
                            .clickable(onClickLabel = hideShowLabel, onClick = onToggle)
                            .semantics { stateDescription = expandedLabel }
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProviderBadge(provider.name, provider.baseUrl, provider.onDevice, size = IconSize.tileSmall, model = provider.model)
            Text(
                providerName(provider.name),
                Modifier.weight(1f).padding(start = Spacing.md),
                style = LocusType.rowTitle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (count != null) {
                SupportingText(
                    count.first.toString(),
                    Modifier.padding(start = Spacing.sm).clearAndSetSemantics { contentDescription = count.second },
                    style = LocusType.mono,
                    maxLines = 1,
                )
            }
            // The row says Show or Hide models to TalkBack (onClickLabel); the chevron shows which way it goes.
            if (canCollapse) {
                Icon(
                    LocusIcons.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.padding(start = Spacing.sm).rotate(if (open) CHEVRON_UP else CHEVRON_DOWN),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (open) {
            section.rows.forEach { r ->
                GroupDivider(inset = 0.dp)
                row(r)
            }
            ProviderCardFooter(section, searching, onRetry)
        }
    }
}

/** Under an open provider's models: the "only the default" hint, and the list's state (loading, failed with Try again, how many more). */
@Composable
private fun ProviderCardFooter(section: PickerSection, searching: Boolean, onRetry: () -> Unit) {
    // Inside the card: the notes take the rows' inset rather than the card's edge.
    val note = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
    Column(Modifier.fillMaxWidth()) {
        if (section.onlyDefault && !searching) SectionNote(stringResource(R.string.chat_modelsheet_only_default), note)
        when (val list = section.list) {
            is ModelList.Failed -> {
                SectionNote(
                    stringResource(if (section.choosing) R.string.chat_modelsheet_load_failed_yours else R.string.chat_modelsheet_load_failed, list.message),
                    Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm),
                )
                TextButton(onClick = onRetry, modifier = Modifier.padding(start = Spacing.sm)) {
                    Text(stringResource(dev.locus.core.designsystem.R.string.common_try_again))
                }
            }
            null, ModelList.Loading -> SectionNote(stringResource(R.string.chat_modelsheet_loading), note)
            is ModelList.Loaded -> if (section.more > 0) SectionNote(pluralStringResource(R.plurals.chat_modelsheet_more, section.more, section.more), note)
        }
    }
}

/**
 * The provider header's count, once its list has loaded: the figure it shows (the models the sheet lists for it) and
 * what TalkBack reads ("8 of 300 models" while it lists only "your models", else "3 models"). Null before the list loads.
 */
internal fun providerCount(resources: Resources, section: PickerSection): Pair<Int, String>? = providerCount(
    resources,
    section.list,
    section.takeIf { it.choosing }?.let { it.shown to it.total },
)

/** [providerCount] from the list and, while choosing, how many of how many it lists. */
internal fun providerCount(resources: Resources, list: ModelList?, chosen: Pair<Int, Int>?): Pair<Int, String>? {
    if (list !is ModelList.Loaded) return null
    return when {
        chosen != null -> chosen.first to resources.getQuantityString(R.plurals.chat_modelsheet_count_chosen, chosen.second, chosen.first, chosen.second)
        else -> list.models.size to resources.getQuantityString(R.plurals.chat_modelsheet_count, list.models.size, list.models.size)
    }
}

/**
 * A model's details, from its row's long press: its name, provider and raw id (the only place the sheet shows it),
 * its context window and abilities as far as they're known, and how it fits this chat.
 */
@Composable
internal fun ModelDetailsSheet(row: PickerRow, catalogOn: Boolean, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    LocusSheet(title = row.title, subtitle = resources.providerName(row.providerName), onDismiss = onDismiss) {
        LocusCard(contentPadding = PaddingValues(0.dp)) {
            // An on-device model's id is its file's key, which means nothing to a person: its file's details instead.
            val detail = row.detail
            if (detail != null) {
                KeyValueRow(stringResource(R.string.chat_modelsheet_details_file), detail)
            } else {
                KeyValueRow(stringResource(R.string.chat_modelsheet_details_id), row.id, mono = true)
            }
            GroupDivider(inset = Spacing.lg)
            KeyValueRow(
                stringResource(R.string.chat_modelsheet_details_context),
                row.caps.contextWindow?.let(::contextLabel) ?: stringResource(R.string.chat_modelsheet_details_unknown),
                mono = row.caps.contextWindow != null,
            )
            abilities(row.caps).forEach { (label, support) ->
                GroupDivider(inset = Spacing.lg)
                KeyValueRow(stringResource(label), supportText(support))
            }
        }
        val fit = listOfNotNull(cantUseLabel(resources, row.fit), unconfirmedLabel(resources, row.fit))
        fit.forEach { SectionNote(it) }
        if (!catalogOn) SettingsLink(SettingsDestination.Models, hint = stringResource(R.string.chat_modelsheet_details_catalog), beforeOpen = onDismiss)
    }
}

private fun abilities(caps: ModelCapabilities): List<Pair<Int, Support>> = listOf(
    R.string.chat_modelsheet_chip_tools to caps.tools,
    R.string.chat_modelsheet_chip_vision to caps.vision,
    R.string.chat_modelsheet_chip_reasoning to caps.reasoning,
)

@Composable
private fun supportText(support: Support): String = stringResource(
    when (support) {
        Support.YES -> R.string.chat_modelsheet_details_yes
        Support.NO -> R.string.chat_modelsheet_details_no
        Support.UNKNOWN -> R.string.chat_modelsheet_details_unknown
    },
)

/** The chevron's turn: up while the group is open, down while it's closed. */
internal const val CHEVRON_UP = -90f
internal const val CHEVRON_DOWN = 90f
