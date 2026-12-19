package dev.locus.feature.tasks

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction

/** What a task row's actions do, for [taskRowCustomActions]: the handlers [TaskRow]'s opened buttons call. */
internal class TaskRowActions(
    val onOpenChat: (String) -> Unit,
    val onHistory: () -> Unit,
    val onTest: () -> Unit,
    val onRunNow: () -> Unit,
    val onEdit: () -> Unit,
    /** Asks first: opens the same confirmation sheet as the Delete button. */
    val onDelete: () -> Unit,
)

/**
 * TalkBack's Actions menu for a task row, so its actions need no expanding. Mirrors the buttons [TaskRow] shows when
 * opened, same order: Open last run (once it has run), History and Test event (an event task), Run now (not while
 * [TaskItem.running], where the button is off), Edit and Delete.
 */
@Composable
internal fun taskRowCustomActions(item: TaskItem, actions: TaskRowActions): List<CustomAccessibilityAction> {
    val openLastRun = stringResource(R.string.tasks_row_action_open_last_run)
    val history = stringResource(R.string.tasks_row_action_history)
    val testEvent = stringResource(R.string.tasks_row_action_test_event)
    val runNow = stringResource(R.string.tasks_row_action_run_now)
    val edit = stringResource(R.string.tasks_row_action_edit)
    val delete = stringResource(R.string.tasks_row_action_delete)
    val task = item.task
    return buildList {
        task.lastConversationId?.let { chat -> add(CustomAccessibilityAction(openLastRun) { actions.onOpenChat(chat); true }) }
        if (task.trigger != null) {
            add(CustomAccessibilityAction(history) { actions.onHistory(); true })
            add(CustomAccessibilityAction(testEvent) { actions.onTest(); true })
        }
        if (!item.running) add(CustomAccessibilityAction(runNow) { actions.onRunNow(); true })
        add(CustomAccessibilityAction(edit) { actions.onEdit(); true })
        add(CustomAccessibilityAction(delete) { actions.onDelete(); true })
    }
}
