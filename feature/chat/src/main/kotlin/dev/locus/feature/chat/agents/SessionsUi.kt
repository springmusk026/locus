package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.AcpSessionPage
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
    ) : SessionsUi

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
            return result.fold(
                onSuccess = { page -> Loaded((before + page.sessions).filter { it.sessionId != own }.distinctBy { it.sessionId }, page.next) },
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
