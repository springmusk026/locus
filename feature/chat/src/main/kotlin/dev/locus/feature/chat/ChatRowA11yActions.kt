package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.Tone

/**
 * TalkBack's Actions menu for a chat row. Mirrors [ChatRowMenuItems], same items, same order, same handlers: Pin or
 * Unpin, Add to home screen (only where the launcher can take it, as the menu's item is enabled only then), Rename
 * (not for a hidden chat), Mute or Unmute, Lock or Unlock, Select, Delete. Delete goes through [RowActions.delete], so the Undo flow
 * is the menu's. Empty when the row has no menu to reach ([selecting]: the row is then a checkbox).
 */
@Composable
internal fun chatRowCustomActions(row: ConversationRow, actions: RowActions, selecting: Boolean = false): List<CustomAccessibilityAction> {
    val feedback = Locus.feedback
    val resources = LocalResources.current
    val pin = stringResource(if (row.conversation.pinned) R.string.chat_home_unpin else R.string.chat_home_pin)
    val homeLabel = stringResource(R.string.chat_home_screen_add)
    val rename = stringResource(R.string.chat_home_rename)
    val mute = stringResource(if (row.muted) R.string.chat_mute_remove else R.string.chat_mute_add)
    val lock = stringResource(if (row.locked) R.string.chat_lock_remove else R.string.chat_lock_add)
    val select = stringResource(R.string.chat_select_action)
    val delete = stringResource(R.string.chat_home_delete)
    val shortcut = actions.homeShortcut
    // Asked once per row rather than per recomposition: supported() asks the launcher (a system-service call).
    val canPin = remember(shortcut) { shortcut?.supported() == true }
    if (selecting) return emptyList()
    return buildList {
        add(CustomAccessibilityAction(pin) { actions.pin(row); true })
        if (shortcut != null && canPin && offersHomeShortcut(row.conversation)) {
            add(
                CustomAccessibilityAction(homeLabel) {
                    shortcut.add(row.conversation.id) { result -> homeShortcutProblem(resources, result)?.let { feedback.show(it, Tone.Critical) } }
                    true
                },
            )
        }
        if (!row.redacted) add(CustomAccessibilityAction(rename) { actions.rename(row); true })
        actions.mute?.takeIf { row.canMute }?.let { onMute -> add(CustomAccessibilityAction(mute) { onMute(row); true }) }
        if (actions.lockAvailable || row.locked) add(CustomAccessibilityAction(lock) { actions.lock(row); true })
        actions.select?.let { onSelect -> add(CustomAccessibilityAction(select) { onSelect(row); true }) }
        add(CustomAccessibilityAction(delete) { actions.delete(row); true })
    }
}
