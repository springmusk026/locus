package dev.locus.feature.chat

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.LocusIcons

/** What a chat row in home's and All chats' lists does. */
internal data class RowActions(
    val open: (ConversationRow) -> Unit,
    /** A search result: open the chat at its matching message. */
    val openAt: (ConversationRow, String) -> Unit,
    val pin: (ConversationRow) -> Unit,
    val rename: (ConversationRow) -> Unit,
    val delete: (ConversationRow) -> Unit,
    val lock: (ConversationRow) -> Unit = {},
    /** The phone has a screen lock, so "Lock chat" is offered. */
    val lockAvailable: Boolean = false,
    /** Mute or unmute the chat's notifications ([rememberChatMuter]); null where it isn't offered. */
    val mute: ((ConversationRow) -> Unit)? = null,
    /** "Select" in a row's menu: All chats with this chat selected (on home, where long-press opens the menu). */
    val select: ((ConversationRow) -> Unit)? = null,
    /** "Add to home screen" (docs/design/android-bridge.md); null where it isn't offered. */
    val homeShortcut: HomeShortcut? = null,
    /** The chat open beside home in two panes, whose row shows as selected; null one screen at a time. */
    val openId: String? = null,
    /** Rows say which provider their chat uses: the page lists chats of more than one. */
    val namesProvider: Boolean = false,
)

/** A chat row's menu (long-press, or its ⋮): pin, add to the home screen, rename, mute, lock, select and delete. [close] closes it. */
@Composable
internal fun ColumnScope.ChatRowMenuItems(row: ConversationRow, actions: RowActions, close: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(if (row.conversation.pinned) R.string.chat_home_unpin else R.string.chat_home_pin)) },
        leadingIcon = { Icon(LocusIcons.Pin, null) },
        onClick = { close(); actions.pin(row) },
    )
    actions.homeShortcut?.takeIf { offersHomeShortcut(row.conversation) }?.let { AddToHomeMenuItem(it, row.conversation.id, close) }
    // A hidden chat's name isn't shown, so it can't be edited until it's unlocked.
    if (!row.redacted) {
        DropdownMenuItem(text = { Text(stringResource(R.string.chat_home_rename)) }, leadingIcon = { Icon(LocusIcons.Note, null) }, onClick = { close(); actions.rename(row) })
    }
    actions.mute?.takeIf { row.canMute }?.let { mute ->
        DropdownMenuItem(
            text = { Text(stringResource(if (row.muted) R.string.chat_mute_remove else R.string.chat_mute_add)) },
            leadingIcon = { Icon(if (row.muted) LocusIcons.Bell else LocusIcons.BellOff, null) },
            onClick = { close(); mute(row) },
        )
    }
    if (actions.lockAvailable || row.locked) {
        DropdownMenuItem(
            text = { Text(stringResource(if (row.locked) R.string.chat_lock_remove else R.string.chat_lock_add)) },
            leadingIcon = { Icon(LocusIcons.Lock, null) },
            onClick = { close(); actions.lock(row) },
        )
    }
    actions.select?.let { select ->
        DropdownMenuItem(text = { Text(stringResource(R.string.chat_select_action)) }, leadingIcon = { Icon(LocusIcons.Check, null) }, onClick = { close(); select(row) })
    }
    DropdownMenuItem(text = { Text(stringResource(R.string.chat_home_delete)) }, leadingIcon = { Icon(LocusIcons.Trash, null) }, onClick = { close(); actions.delete(row) })
}
