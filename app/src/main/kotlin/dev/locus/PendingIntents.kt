package dev.locus

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.mapNotNull
import javax.inject.Inject

/**
 * The intents MainActivity was started or resumed with that haven't been handled yet: a notification's chat, a
 * share, a launch action (the voice tile, a widget, a shortcut). One waits here while setup runs ([AppIntents.handle]
 * waits for it). Kept in [state], so it survives the activity being recreated (rotation, a dark-mode switch) and the
 * process dying while the user is away (#678). Each is dropped once handled, so none is handled twice.
 */
internal class PendingIntents(private val state: SavedStateHandle) {
    private val waiting = state.getStateFlow(KEY, ArrayList<Intent>())

    /** Adds [intent] after those already waiting; past [MAX_WAITING], the oldest goes. */
    fun offer(intent: Intent) {
        state[KEY] = ArrayList((waiting.value + intent).takeLast(MAX_WAITING))
    }

    /**
     * Hands each waiting intent to [handle], oldest first, as they come, until cancelled. One is dropped only once
     * [handle] has returned: cancelled while it waits for setup (the activity went), it stays for the next collector.
     */
    suspend fun handleEach(handle: suspend (Intent) -> Unit) {
        // A state flow gives the latest list once handle returns, so the intent just dropped never comes twice.
        waiting.mapNotNull { it.firstOrNull() }.collect { intent ->
            handle(intent)
            state[KEY] = ArrayList(waiting.value.filterNot { it === intent })
        }
    }

    companion object {
        const val KEY = "dev.locus.waiting_intents"

        /** More than a user can start during one setup; a bound keeps the saved state small. */
        const val MAX_WAITING = 4
    }
}

/** [PendingIntents] for MainActivity: scoped to the activity, so the waiting intents outlive its recreation. */
@HiltViewModel
class LaunchIntentsViewModel @Inject constructor(state: SavedStateHandle) : ViewModel() {
    internal val pending = PendingIntents(state)
}
