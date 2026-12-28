package dev.locus.feature.tasks

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import dev.locus.core.data.outbox.DeliveryState
import dev.locus.core.data.outbox.DeliveryStatus

/** What a task row's actions do, for [taskRowCustomActions]: the handlers [TaskRow]'s opened buttons call. */
internal class TaskRowActions(
    val onOpenChat: (String) -> Unit,
    val onHistory: () -> Unit,
    val onTest: () -> Unit,
    val onRunNow: () -> Unit,
    val onEdit: () -> Unit,
    /** Opens a new task's sheet filled in from this one. */
    val onDuplicate: () -> Unit,
    /** Asks first: opens the same confirmation sheet as the Delete button. */
    val onDelete: () -> Unit,
    /** The delivery box's Retry: sends the task's queued or given-up results again. */
    val onRetryDelivery: () -> Unit,
)

/**
 * TalkBack's Actions menu for a task row, so its actions need no expanding. Mirrors the buttons [TaskRow] shows when
 * opened, same order: Retry delivery (while the delivery box's Retry is on: queued or given up, not while it sends),
 * Open last run (once it has run), History and Test event (an event task), Run now (not while
 * [TaskItem.running], where the button is off), Edit, Duplicate and Delete.
 */
@Composable
internal fun taskRowCustomActions(item: TaskItem, actions: TaskRowActions): List<CustomAccessibilityAction> {
    val openLastRun = stringResource(R.string.tasks_row_action_open_last_run)
    val history = stringResource(R.string.tasks_row_action_history)
    val testEvent = stringResource(R.string.tasks_row_action_test_event)
    val runNow = stringResource(R.string.tasks_row_action_run_now)
    val edit = stringResource(R.string.tasks_row_action_edit)
    val duplicate = stringResource(R.string.tasks_row_action_duplicate)
    val delete = stringResource(R.string.tasks_row_action_delete)
    val retryDelivery = stringResource(R.string.tasks_row_action_retry_delivery)
    val task = item.task
    return buildList {
        if (canRetryDelivery(item.delivery)) add(CustomAccessibilityAction(retryDelivery) { actions.onRetryDelivery(); true })
        task.lastConversationId?.let { chat -> add(CustomAccessibilityAction(openLastRun) { actions.onOpenChat(chat); true }) }
        if (task.trigger != null) {
            add(CustomAccessibilityAction(history) { actions.onHistory(); true })
            add(CustomAccessibilityAction(testEvent) { actions.onTest(); true })
        }
        if (!item.running) add(CustomAccessibilityAction(runNow) { actions.onRunNow(); true })
        add(CustomAccessibilityAction(edit) { actions.onEdit(); true })
        add(CustomAccessibilityAction(duplicate) { actions.onDuplicate(); true })
        add(CustomAccessibilityAction(delete) { actions.onDelete(); true })
    }
}

/** Whether [DeliveryBlock]'s Retry is shown and on: a delivery that waits or was given up (it's off while it sends). */
internal fun canRetryDelivery(status: DeliveryStatus?): Boolean =
    status != null && status.state != DeliveryState.DELIVERED && status.state != DeliveryState.SENDING
