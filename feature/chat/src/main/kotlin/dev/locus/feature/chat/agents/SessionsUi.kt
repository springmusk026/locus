package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.AcpSessionPage
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R

/**
 * The agent's earlier sessions sheet (docs/design/external-agents.md, "Earlier sessions"). The last list shows at once
 * when there is one ([refreshing] while the agent is asked again, [refreshFailed] when that didn't work), else Loading.
 */
internal sealed interface SessionsUi {
    data object Loading : SessionsUi

    data class Loaded(
        val sessions: List<AcpSessionInfo>,
        val next: String?,
        val loadingMore: Boolean = false,
        /** The list is the last one Locus got; the agent is being asked for a newer one. */
        val refreshing: Boolean = false,
        /** Asking again failed: the list is the last one Locus got. */
        val refreshFailed: Boolean = false,
        /** A session being deleted (session/delete), or the one that couldn't be. */
        val deletion: Deletion? = null,
        /** Sessions deleted while the sheet is open: kept out of a list the agent made before it deleted them. */
        val gone: Set<String> = emptySet(),
    ) : SessionsUi {
        /** [sessionId]'s delete went through ([error] null: it leaves the list) or failed with [error]. */
        fun deleted(sessionId: String, error: Throwable?): Loaded = if (error == null) {
            copy(sessions = sessions.filter { it.sessionId != sessionId }, deletion = null, gone = gone + sessionId)
        } else {
            copy(deletion = Deletion(sessionId, busy = false, error = error.message ?: error.javaClass.simpleName))
        }
    }

    /** Deleting [sessionId]: [busy] while the agent is asked, then [error] when it refused. */
    data class Deletion(val sessionId: String, val busy: Boolean, val error: String? = null)

    data class Failed(val message: String) : SessionsUi

    companion object {
        /** The sheet as it opens: [cached] (the last first page, without [own]) while the agent is asked again, else Loading. */
        fun opening(cached: AcpSessionPage?, own: String? = null): SessionsUi =
            cached?.let { Loaded(it.sessions.filter { s -> s.sessionId != own }, it.next, refreshing = true) } ?: Loading

        /**
         * The sheet once the agent answered ([result]) the ask for [cursor]'s page: the page (after the ones shown for a later
         * page), or the error; a failed refresh keeps the last list and says so. Null when the sheet was closed meanwhile.
         */
        fun answered(now: SessionsUi?, cursor: String?, result: Result<AcpSessionPage>, own: String? = null): SessionsUi? {
            if (now == null) return null
            val shown = now as? Loaded
            val before = shown?.sessions.takeIf { cursor != null }.orEmpty()
            // A delete running or refused, and the sessions deleted, outlast a new answer.
            val deletion = shown?.deletion
            val gone = shown?.gone.orEmpty()
            return result.fold(
                onSuccess = { page ->
                    val sessions = (before + page.sessions).filter { it.sessionId != own && it.sessionId !in gone }.distinctBy { it.sessionId }
                    Loaded(sessions, page.next, deletion = deletion, gone = gone)
                },
                onFailure = { e ->
                    when {
                        shown != null && cursor == null -> shown.copy(refreshing = false, refreshFailed = true)
                        shown != null -> shown.copy(loadingMore = false, refreshFailed = true)
                        else -> Failed(e.message ?: e.javaClass.simpleName)
                    }
                },
            )
        }
    }
}

/** Over a list shown from last time: that it's being checked, or that checking failed, with Retry. */
@Composable
internal fun RefreshLine(state: SessionsUi.Loaded, onRetry: () -> Unit) {
    when {
        state.refreshing -> StatusLine(stringResource(R.string.external_sessions_refreshing), Tone.Live)
        state.refreshFailed -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StatusLine(stringResource(R.string.external_sessions_refresh_failed), Tone.Caution, Modifier.weight(1f))
            TextButton(onClick = onRetry) { Text(stringResource(R.string.external_retry)) }
        }
    }
}

/**
 * The sessions, each opening as its own chat. With [onDelete], each row has Delete, asked first in a sheet that shows the
 * agent working and its refusal; a session it deleted leaves the list and the sheet closes.
 */
@Composable
internal fun SessionRows(
    agentName: String,
    state: SessionsUi.Loaded,
    onOpen: (AcpSessionInfo) -> Unit,
    onDelete: ((AcpSessionInfo) -> Unit)?,
    /** The session whose Delete is asked about as the list first shows (previews). */
    initiallyAsking: String? = null,
) {
    var asking by rememberSaveable { mutableStateOf(initiallyAsking) }
    // The delete state as the sheet was opened: an error from an earlier ask isn't this ask's.
    var before by remember { mutableStateOf<SessionsUi.Deletion?>(null) }
    CardGroup {
        state.sessions.forEachIndexed { i, s ->
            if (i > 0) GroupDivider()
            val title = if (s.locked) stringResource(R.string.chat_lock_hidden_title) else s.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.external_sessions_untitled)
            ListRow(
                title = title,
                subtitle = listOfNotNull(s.updatedAt?.let(::sessionTime), s.cwd).joinToString(" · "),
                onClick = { onOpen(s) },
                trailing = {
                    if (onDelete != null) {
                        IconButton(onClick = { before = state.deletion; asking = s.sessionId }) {
                            Icon(LocusIcons.Trash, contentDescription = stringResource(R.string.external_sessions_delete_named, title))
                        }
                    }
                    RowChevron()
                },
            )
        }
    }
    val target = state.sessions.firstOrNull { it.sessionId == asking }
    // Deleted (gone from the list) or the list changed under it: nothing left to ask about.
    LaunchedEffect(target, asking) { if (asking != null && target == null) asking = null }
    SheetFor(target?.takeIf { onDelete != null }?.let { it to state.deletion }) { (asked, answer) ->
        val deletion = answer?.takeIf { it.sessionId == asked.sessionId && it !== before }
        ConfirmSheet(
            title = stringResource(R.string.external_sessions_delete_title),
            message = stringResource(R.string.external_sessions_delete_body, agentName),
            confirmLabel = stringResource(R.string.external_sessions_delete),
            onConfirm = { onDelete?.invoke(asked) },
            onDismiss = { asking = null },
            tone = Tone.Critical,
            busy = deletion?.busy == true,
            error = deletion?.error,
        )
    }
}
