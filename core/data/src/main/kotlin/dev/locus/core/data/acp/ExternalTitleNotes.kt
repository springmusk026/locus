package dev.locus.core.data.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/** A chat's title notes ([ExternalTitles]) in its session's state, saved with the transcript ([persist]). */
internal class ExternalTitleNotes(private val state: MutableStateFlow<ExternalChatState>, private val persist: () -> Unit) {
    /** Notes [title] as Locus's own ([ExternalTitles.auto]), [fromAgent] when it's the agent's; returns the notes before. */
    fun note(title: String, fromAgent: Boolean): ExternalTitles {
        val before = state.getAndUpdate { s -> s.withTitles(s.transcript.titles.copy(auto = title, fromAgent = fromAgent)) }
        persist()
        return before.transcript.titles
    }

    /** Back to [before], unless another title than [noted] was noted meanwhile (what the agent stored is kept). */
    fun restore(noted: String, before: ExternalTitles) {
        state.update { s -> if (s.transcript.titles.auto == noted) s.withTitles(before.copy(sent = s.transcript.titles.sent, typed = s.transcript.titles.typed)) else s }
        persist()
    }

    /**
     * Has the agent store the user's [title] by [setTitle] (session/set_title); returns the title it stored, or null when it
     * refused. Noted with the user's own spelling when that differs.
     */
    suspend fun push(title: String, setTitle: suspend () -> String?): String? {
        // runCatching: an agent refuses a title in its own ways; the chat keeps the user's all the same.
        val stored = runCatching { setTitle() }.onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return null
        state.update { s -> s.withTitles(s.transcript.titles.copy(sent = stored, typed = title.takeIf { it != stored })) }
        persist()
        return stored
    }

    private fun ExternalChatState.withTitles(titles: ExternalTitles) = copy(transcript = transcript.copy(titles = titles))
}
