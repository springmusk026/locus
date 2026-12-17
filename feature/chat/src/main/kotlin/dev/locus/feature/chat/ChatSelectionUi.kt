package dev.locus.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusTopBar
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.ui.largeFont

/**
 * All chats' top bar while chats are selected, Material's contextual app bar: Close ends the selection, the title
 * counts it (announced as it changes), then Pin or Unpin, Export and Delete, with Select all under More.
 */
@Composable
internal fun SelectionTopBar(count: Int, allSelected: Boolean, pins: Boolean, actions: SelectionActions) {
    var more by remember { mutableStateOf(false) }
    LocusTopBar( // design-exception: the contextual bar takes the place of All chats' own LocusTopBar, inside its Scaffold
        pluralStringResource(R.plurals.chat_select_count, count, count),
        onBack = actions.close,
        backIcon = LocusIcons.Close,
        backLabel = stringResource(R.string.chat_select_close),
        liveTitle = true,
    ) {
        // At a large font the count needs the room: Pin and Export move under More, Delete stays in sight.
        val compact = largeFont()
        val pinLabel = stringResource(if (pins) R.string.chat_home_pin else R.string.chat_home_unpin)
        val exportLabel = stringResource(R.string.chat_select_export)
        if (!compact) {
            IconButton(onClick = actions.pin) { Icon(LocusIcons.Pin, contentDescription = pinLabel) }
            IconButton(onClick = actions.export) { Icon(LocusIcons.Share, contentDescription = exportLabel) }
        }
        IconButton(onClick = actions.delete) { Icon(LocusIcons.Trash, contentDescription = stringResource(R.string.chat_home_delete)) }
        Box {
            IconButton(onClick = { more = true }) {
                Icon(LocusIcons.More, contentDescription = stringResource(R.string.chat_select_more))
            }
            DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                if (compact) {
                    DropdownMenuItem(text = { Text(pinLabel) }, leadingIcon = { Icon(LocusIcons.Pin, null) }, onClick = { more = false; actions.pin() })
                    DropdownMenuItem(text = { Text(exportLabel) }, leadingIcon = { Icon(LocusIcons.Share, null) }, onClick = { more = false; actions.export() })
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_select_all)) },
                    leadingIcon = { Icon(LocusIcons.Check, null) },
                    enabled = !allSelected,
                    onClick = { more = false; actions.selectAll() },
                )
            }
        }
    }
}

/** A selected chat's leading mark, in place of its logo: a check on the accent. */
@Composable
internal fun SelectedMark() {
    Box(
        Modifier.size(IconSize.tile).background(MaterialTheme.colorScheme.primary, MaterialTheme.shapes.small),
        contentAlignment = Alignment.Center,
    ) {
        Icon(LocusIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(IconSize.small))
    }
}

/**
 * "Delete 3 chats?": the count, never titles (a locked chat's isn't shown), and what else happens: chats working now
 * are stopped first, coding agents' sessions are closed.
 */
@Composable
internal fun DeleteChatsSheet(
    plan: DeletePlan,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    /** One chat from its menu: named, as before; the same notes about a running task or an agent (#555). */
    chatTitle: String? = null,
) {
    val count = plan.ids.size
    ConfirmSheet(
        title = if (chatTitle != null) stringResource(R.string.chat_home_delete_title) else pluralStringResource(R.plurals.chat_select_delete_title, count, count),
        message = if (chatTitle != null) stringResource(R.string.chat_home_delete_body, chatTitle) else stringResource(R.string.chat_select_delete_body),
        confirmLabel = stringResource(R.string.chat_home_delete),
        tone = Tone.Critical,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        content = if (plan.working == 0 && plan.agents == 0) {
            null
        } else {
            {
                val working = if (chatTitle != null) stringResource(R.string.chat_home_delete_working) else pluralStringResource(R.plurals.chat_select_delete_working, plan.working, plan.working)
                val agents = if (chatTitle != null) stringResource(R.string.chat_home_delete_agent) else pluralStringResource(R.plurals.chat_select_delete_agents, plan.agents, plan.agents)
                if (plan.working > 0) WrappingStatusLine(working, Tone.Caution, maxLines = 4)
                if (plan.agents > 0) SupportingText(agents)
            }
        },
    )
}
