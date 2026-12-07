package dev.locus.core.data.agent

import android.content.Context
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * External-agent chats with a turn running (docs/design/external-agents.md, "Background"). [AgentService]
 * counts them with Locus's own runs, so the process stays in the foreground while an agent works and the
 * service stops when the last turn ends, as for a normal run.
 */
@Singleton
class ExternalRuns @Inject constructor(@param:ApplicationContext private val context: Context) {
    private val _active = MutableStateFlow<Set<String>>(emptySet())
    val active: StateFlow<Set<String>> = _active.asStateFlow()

    fun busy(chatId: String, on: Boolean) {
        _active.update { if (on) it + chatId else it - chatId }
        if (on) {
            // Started from the user's tap with the app on screen, which Android allows; refused, the turn still runs.
            runCatching { ContextCompat.startForegroundService(context, AgentService.intent(context)) }
        }
    }
}
