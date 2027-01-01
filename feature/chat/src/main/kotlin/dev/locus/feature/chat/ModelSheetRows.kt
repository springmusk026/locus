package dev.locus.feature.chat

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dev.locus.core.designsystem.ChatGlyphs
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.fill
import dev.locus.core.designsystem.labelRes
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ModelLogo
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.llm.Support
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
    JoinedList {
        piece {
            ListRow(
                title = row.title,
                subtitle = listOf(where, resources.providerName(row.providerName)).joinToString(" · "),
                titleMaxLines = 2,
                subtitleMaxLines = 2,
                leading = { ModelLogo(row.id, size = IconSize.tileSmall) },
                meta = retirementMeta(row, effort?.takeIf { large }),
                trailing = {
                    row.caps.contextWindow?.let { ContextLabel(it) }
                    if (!large) effort?.invoke()
                },
            )
        }
    }
}

/** The colour of a picked model's or agent's piece in the sheet's lists; null for the others. */
internal fun pickedFill(picked: Boolean): (@Composable () -> Color)? = if (picked) ({ Tone.Brand.fill() }) else null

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
 * exceptions (no tools, no vision), the context window in mono, and the check on the picked row, whose piece is also
 * filled in the accent's wash ([pickedFill]). Long press opens [menu].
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
    Box {
        ListRow(
            title = row.title,
            subtitle = subtitle,
            titleMaxLines = 2,
            subtitleMaxLines = 2,
            enabled = row.pickable,
            modifier = Modifier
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
            meta = retirementMeta(row),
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
private fun ModelRowTrailing(row: PickerRow, onAdd: () -> Unit) = Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
) {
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

/** The chevron's turn: up while the group is open, down while it's closed. */
internal const val CHEVRON_UP = -90f
internal const val CHEVRON_DOWN = 90f
