package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.remote.SyncConflict
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Tone
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** How many file names the banner lists before "and N more". */
private const val SHOWN_FILES = 3

/**
 * Files of this chat's project that had changed on both the phone and [alias] when they were synced: [alias]'s
 * version is in the project, the phone's in the workspace trash (docs/design/remote-execution.md).
 */
@Immutable
data class ChatSyncConflict(val projectId: String, val alias: String, val paths: List<String>)

/** The conflict banner's buttons: the workspace trash, where Restore is, and Dismiss. */
internal class SyncConflictActions(val openTrash: () -> Unit = {}, val dismiss: () -> Unit = {})

/** One chat's view of [conflicts] (RemoteExecution's, per project id), and Dismiss through [dismissProject]. */
internal class ChatSyncConflicts(
    private val conflicts: Flow<Map<String, SyncConflict>>,
    private val dismissProject: suspend (projectId: String) -> Unit,
) {
    /** The conflict of the project [projectId] names: null for no project, or one that runs on the phone (unlinked). */
    fun of(projectId: Flow<String?>): Flow<ChatSyncConflict?> = combine(projectId, conflicts) { id, all ->
        id?.let(all::get)?.takeIf { it.paths.isNotEmpty() }?.let { ChatSyncConflict(id, it.alias, it.paths) }
    }.distinctUntilChanged()

    suspend fun dismiss(conflict: ChatSyncConflict) = dismissProject(conflict.projectId)
}

/** "a.txt, b.txt, c.txt and 2 more": the first [SHOWN_FILES] file names, then how many others. */
internal fun syncConflictFiles(resources: Resources, paths: List<String>): String {
    val list = paths.take(SHOWN_FILES).map { it.substringAfterLast('/') }
        .reduce { a, b -> resources.getString(R.string.chat_sync_conflict_list_join, a, b) }
    val more = paths.size - SHOWN_FILES
    return if (more > 0) resources.getQuantityString(R.plurals.chat_sync_conflict_more, more, list, more) else list
}

/** In the dock until dismissed: the files that changed on both sides, and where the phone's versions went. */
@Composable
internal fun SyncConflictBanner(conflict: ChatSyncConflict, actions: SyncConflictActions, modifier: Modifier = Modifier) {
    val count = conflict.paths.size
    Banner(
        stringResource(R.string.chat_sync_conflict_body, conflict.alias, syncConflictFiles(LocalResources.current, conflict.paths)),
        Tone.Caution,
        modifier,
        title = pluralStringResource(R.plurals.chat_sync_conflict_title, count, count),
        actionsBelow = true,
    ) {
        TextButton(onClick = actions.dismiss) { Text(stringResource(R.string.chat_sync_conflict_dismiss)) }
        TextButton(onClick = actions.openTrash) { Text(stringResource(R.string.chat_sync_conflict_open_trash)) }
    }
}
