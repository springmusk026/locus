package dev.locus.core.data.agent

import android.content.Context
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * External-agent chats with a turn running (docs/design/external-agents.md, "Background"). [AgentService]
 * counts them with Locus's own runs, so the process stays in the foreground while an agent works and the
 * service stops when the last turn ends, as for a normal run.
 */
@Singleton
class ExternalRuns @Inject constructor(@param:ApplicationContext private val context: Context) {
    /**
     * How many turns (installs, sign-ins) each key has running. A count, not a set (#534): a turn's end that lands after
     * the next turn of the same chat began (the queue sends straight on) must not clear the chat while that turn runs.
     */
    private val counts = MutableStateFlow<Map<String, Int>>(emptyMap())

    private val _active = MutableStateFlow<Set<String>>(emptySet())
    val active: StateFlow<Set<String>> = _active.asStateFlow()

    /** One more ([on]) or one fewer turn running for [chatId]; every `true` is matched by one `false`. */
    fun busy(chatId: String, on: Boolean) {
        change { all ->
            val n = (all[chatId] ?: 0) + if (on) 1 else -1
            if (n > 0) all + (chatId to n) else all - chatId
        }
        if (on) {
            // Started from the user's tap with the app on screen, which Android allows; refused, the turn still runs.
            runCatching { ContextCompat.startForegroundService(context, AgentService.intent(context)) }
        }
    }

    /** Nothing runs for [chatId] any more, whatever is still counted: its chat was deleted or given back, its agent stopped. */
    fun clear(chatId: String) = change { it - chatId }

    private fun change(transform: (Map<String, Int>) -> Map<String, Int>) = synchronized(counts) {
        counts.value = transform(counts.value)
        _active.value = counts.value.keys
    }
}
