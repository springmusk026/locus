package dev.locus.core.data.acp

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
        state.update { s -> if (s.transcript.titles.auto == noted) s.withTitles(before.copy(sent = s.transcript.titles.sent)) else s }
        persist()
    }

    /** The agent stored [title] (session/set_title). */
    fun stored(title: String) {
        state.update { s -> s.withTitles(s.transcript.titles.copy(sent = title)) }
        persist()
    }

    private fun ExternalChatState.withTitles(titles: ExternalTitles) = copy(transcript = transcript.copy(titles = titles))
}
