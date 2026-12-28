package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Tone
import dev.locus.core.ui.rememberUnlock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import dev.locus.core.designsystem.R as DesignR

/** A chat delete asked for: what goes, and the chat's row when it's one chat from its menu (the sheet names it). */
private data class DeleteRequest(val plan: DeletePlan, val row: ConversationRow?)

/** Starts a delete of [DeletePlan]'s chats; [row] is the chat when it's one from its row's menu. */
@Stable
internal class ChatDeletion(val request: (plan: DeletePlan, row: ConversationRow?) -> Unit)

/**
 * How chats are deleted from All chats and home's menu (docs/design/chat-selection.md). A locked chat in the plan
 * asks for the device unlock first; nothing happens if it's declined. Then:
 *  - a plan with working chats (running, or waiting for an approval) shows the confirm sheet, and Delete deletes at
 *    once: a deferred delete would leave the run acting, and stopping it can't be taken back;
 *  - any other plan has no sheet: the view model stages the chats (they leave the lists and its undo window starts),
 *    a message offers Undo, and the message going away without it commits them sooner. A staged chat opened
 *    meanwhile (its notification, a shortcut) is the user's again: it is kept, and Undo counts it as brought back.
 * Hosts the confirm sheet and the messages for how a committed delete ended. [onStart] runs when the delete
 * starts (the selection clears).
 */
@Composable
internal fun rememberChatDeletion(actions: HomeActions, onStart: () -> Unit): ChatDeletion {
    val current by rememberUpdatedState(actions)
    val started by rememberUpdatedState(onStart)
    // Read by the remembered request below at the time it runs, so none of them is the first composition's.
    val feedback by rememberUpdatedState(Locus.feedback)
    val resources by rememberUpdatedState(LocalResources.current)
    val undo by rememberUpdatedState(stringResource(DesignR.string.common_undo))
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf<DeleteRequest?>(null) }
    var unlocking by remember { mutableStateOf<DeleteRequest?>(null) }
    DeleteOutcomeMessages(actions.deleteOutcomes)
    // A delete still in its window whose message went with an earlier host (Back finished the activity, a rotation)
    // offers its Undo again here (#712); one this host already shows (back from a chat) isn't shown twice.
    val host = Locus.feedback
    LaunchedEffect(host) {
        current.unofferedDeletes(host).forEach { offerUndo(current, it, host, resources, undo) }
    }
    fun proceed(request: DeleteRequest) {
        if (request.plan.needsConfirm) {
            confirm = request
        } else if (stageWithUndo(current, request.plan.ids, feedback, resources, undo)) {
            started()
        }
    }
    val unlock = actions.appLock?.let { lock ->
        rememberUnlock(
            lock,
            stringResource(R.string.chat_select_unlock_delete),
            onSucceeded = { unlocking?.let { unlocking = null; proceed(it) } },
            onCancel = { unlocking = null },
        )
    }
    SheetFor(confirm) { request ->
        DeleteChatsSheet(
            request.plan,
            onConfirm = {
                confirm = null
                started()
                reportDelete(scope, feedback, resources, request.plan.ids.size, current.onDeleteChats(request.plan.ids))
            },
            onDismiss = { confirm = null },
            chatTitle = request.row?.shownTitle(),
        )
    }
    return remember(unlock) {
        ChatDeletion { plan, row ->
            val request = DeleteRequest(plan, row)
            if (plan.needsUnlock && unlock != null) {
                unlocking = request
                unlock.launcher.launch()
            } else {
                proceed(request)
            }
        }
    }
}

/**
 * Stages [ids]' delete and offers Undo ([offerUndo]). False when nothing was staged (none of them is listed any more).
 */
private fun stageWithUndo(actions: HomeActions, ids: List<String>, feedback: LocusFeedback, resources: Resources, undo: String): Boolean {
    val staged = actions.onStageDelete(ids, feedback)
    if (staged.isEmpty()) return false
    offerUndo(actions, staged, feedback, resources, undo)
    return true
}

/**
 * "Chat deleted" with Undo for the staged chats [staged] on [feedback]; the message going away without Undo commits them now
 * rather than at the end of their backstop.
 */
private fun offerUndo(actions: HomeActions, staged: List<String>, feedback: LocusFeedback, resources: Resources, undo: String) {
    feedback.show(
        resources.getQuantityString(R.plurals.chat_select_deleted_undo, staged.size, staged.size),
        action = undo,
        onAction = {
            if (actions.onUndoDelete(staged).isEmpty()) feedback.show(resources.getString(R.string.chat_select_undo_too_late))
        },
        // How it ends is reported by the view model (DeleteOutcomeMessages), whichever commit happens first.
        onDismiss = { actions.onCommitDelete(staged) },
    )
}

/** Says how a confirmed (immediate) delete ended, once the view model has finished it. */
private fun reportDelete(scope: CoroutineScope, feedback: LocusFeedback, resources: Resources, asked: Int, done: Deferred<Int>) {
    scope.launch {
        val gone = done.await()
        val failed = asked - gone
        if (failed > 0) {
            feedback.show(resources.getQuantityString(R.plurals.chat_select_delete_failed, failed, failed), Tone.Critical)
        } else {
            feedback.show(resources.getQuantityString(R.plurals.chat_select_deleted, gone, gone))
        }
    }
}

/** The messages for an undoable delete that kept chats (they started working, or the user opened them) or failed to delete some. */
@Composable
private fun DeleteOutcomeMessages(outcomes: Flow<DeleteOutcome>) {
    val feedback by rememberUpdatedState(Locus.feedback)
    val resources by rememberUpdatedState(LocalResources.current)
    LaunchedEffect(outcomes) {
        outcomes.collect { outcome ->
            if (outcome.failed > 0) {
                feedback.show(resources.getQuantityString(R.plurals.chat_select_delete_failed, outcome.failed, outcome.failed), Tone.Critical)
            }
            if (outcome.keptWorking > 0) {
                feedback.show(resources.getQuantityString(R.plurals.chat_select_delete_kept_working, outcome.keptWorking, outcome.keptWorking))
            }
            if (outcome.keptInUse > 0) {
                feedback.show(resources.getQuantityString(R.plurals.chat_select_delete_kept_in_use, outcome.keptInUse, outcome.keptInUse))
            }
        }
    }
}
