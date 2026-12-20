package dev.locus.feature.chat

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.tasks.ScheduledRun
import dev.locus.core.designsystem.LocusIcons

/** What a user message's menu does: [repeatAsTask] is null where it isn't offered ([repeatAsTaskOffer]). */
internal class UserMessageActions(
    val copy: () -> Unit,
    val edit: () -> Unit,
    val fork: () -> Unit,
    val repeatAsTask: (() -> Unit)? = null,
)

/**
 * The items of a user message's long-press menu: Copy, and (not in an imported [archive]) Edit, Fork, Repeat as a
 * task when [actions] has it, and [historyMenu]'s Rewind and Summarise. Each item calls [close] first. Its own
 * composable so the menu can be drawn on a menu-like surface in screenshots: the popup around it isn't
 * something Robolectric finishes drawing.
 */
@Composable
internal fun ColumnScope.UserMessageMenuItems(
    archive: Boolean,
    branchEnabled: Boolean,
    actions: UserMessageActions,
    historyMenu: @Composable (close: () -> Unit) -> Unit,
    close: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(stringResource(R.string.chat_screen_copy)) },
        leadingIcon = { Icon(LocusIcons.Copy, null) },
        onClick = { close(); actions.copy() },
    )
    if (!archive) {
        DropdownMenuItem(text = { Text(stringResource(R.string.chat_screen_edit)) }, leadingIcon = { Icon(LocusIcons.Edit, null) }, enabled = branchEnabled, onClick = { close(); actions.edit() })
        DropdownMenuItem(text = { Text(stringResource(R.string.chat_screen_fork)) }, leadingIcon = { Icon(LocusIcons.Branch, null) }, onClick = { close(); actions.fork() })
        actions.repeatAsTask?.let { repeat ->
            DropdownMenuItem(text = { Text(stringResource(R.string.chat_screen_repeat_as_task)) }, leadingIcon = { Icon(LocusIcons.Clock, null) }, onClick = { close(); repeat() })
        }
        historyMenu(close)
    }
}

/**
 * TalkBack's Actions menu for a user message. Mirrors [UserMessageMenuItems], same items, same order: Copy, and (not
 * in an [archive]) Edit while [branchEnabled] (the menu greys it otherwise), Fork, Repeat as a task when [actions] has
 * it, and [history]'s Rewind and Summarise.
 */
@Composable
internal fun userMessageCustomActions(
    archive: Boolean,
    branchEnabled: Boolean,
    actions: UserMessageActions,
    history: HistoryA11y?,
): List<CustomAccessibilityAction> {
    val copy = stringResource(R.string.chat_screen_copy)
    val edit = stringResource(R.string.chat_screen_edit)
    val fork = stringResource(R.string.chat_screen_fork)
    val repeat = stringResource(R.string.chat_screen_repeat_as_task)
    val historyActions = historyCustomActions(history)
    return buildList {
        add(CustomAccessibilityAction(copy) { actions.copy(); true })
        if (!archive) {
            if (branchEnabled) add(CustomAccessibilityAction(edit) { actions.edit(); true })
            add(CustomAccessibilityAction(fork) { actions.fork(); true })
            actions.repeatAsTask?.let { run -> add(CustomAccessibilityAction(repeat) { run(); true }) }
            addAll(historyActions)
        }
    }
}

/**
 * What "Repeat as a task" does for a message, or null when it isn't offered: the message has no text (or only
 * spaces), it is in an imported [archive], or the chat has no [repeat] action (no way to open Tasks). The
 * action it returns passes [text] on as it is, except that a scheduled run's own prompt loses the note Locus added
 * for the model ([ScheduledRun.withoutRunNote]): the new task adds its own.
 */
internal fun repeatAsTaskOffer(text: String, archive: Boolean, repeat: ((String) -> Unit)?): (() -> Unit)? =
    repeat?.takeIf { !archive && text.isNotBlank() }?.let { action -> { action(ScheduledRun.withoutRunNote(text)) } }
