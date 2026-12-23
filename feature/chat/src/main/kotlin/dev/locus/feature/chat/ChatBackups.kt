package dev.locus.feature.chat

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.agent.RunFailure
import dev.locus.core.model.BackupLimit
import dev.locus.core.model.BackupUse

/**
 * One chat's backup models on its screen (docs/design/fallbacks.md, "Per project and chat"): the [choice] its options
 * sheet shows (null where the chat uses none), saving one, and its project's editor for a failure banner's action.
 */
@Stable
internal class ChatBackups(val choice: ChatBackupChoice?, val set: (BackupUse) -> Unit, val onEditProject: (() -> Unit)?) {
    /**
     * What the failure banner's button does for [limit]: a project's opens its editor, which needs the chat's project; a
     * chat's opens its backup sheet ([openSheet]), which needs a choice to show. Null when it couldn't act.
     */
    fun openerFor(limit: BackupLimit, openSheet: () -> Unit): (() -> Unit)? = if (limit.byChat) openSheet.takeIf { choice != null } else onEditProject
}

/** [conversationId]'s [ChatBackups], from its own small view model; [projectId] is the chat's project, for its editor. */
@Composable
internal fun rememberChatBackups(
    conversationId: String,
    projectId: String?,
    onEditProject: (String) -> Unit,
    viewModel: ChatBackupViewModel = hiltViewModel<ChatBackupViewModel, ChatBackupViewModel.Factory>(key = "backups-$conversationId") { it.create(conversationId) },
): ChatBackups {
    val choice by viewModel.choice.collectAsStateWithLifecycle()
    return remember(viewModel, choice, projectId, onEditProject) {
        ChatBackups(choice, viewModel::set, projectId?.let { id -> { onEditProject(id) } })
    }
}

/**
 * The failure banner's way to the setting that left backups out ([RunFailure.backupLimit]): a quiet text button
 * beside Try again, which stays the banner's last action. None when the failure has no such limit, or the limit has
 * nothing to open here ([ChatBackups.openerFor]).
 */
@Composable
internal fun BackupLimitAction(failure: RunFailure, actions: FailureActions) {
    val limit = failure.backupLimit ?: return
    val open = actions.onBackupLimit?.invoke(limit) ?: return
    TextButton(onClick = open) { Text(stringResource(backupLimitActionRes(limit))) }
}
