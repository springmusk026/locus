package dev.locus.core.data.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The agent's reply and thought as they stream in, joined before they reach the chat's [state]
 * (docs/design/external-agents.md, "Streaming"). An agent sends 30 to 100 chunks a second; each one put straight into
 * the state copied the transcript's list and the whole message's text, and woke every observer of the chat.
 *
 * A chunk that continues the message the transcript ends with is held, with that message's key, and joined into it at
 * most every [intervalMs]; the first chunk of a message goes in at once, so a new message shows straight away. Held
 * text always belongs to a message already in the transcript and goes into that message by its key, so whatever is
 * added meanwhile (a tool call, a notice, a steered message) can't change where it ends up: the transcript is the one
 * [ExternalTranscript.apply] gives chunk by chunk. Anything else that arrives puts what's held in first.
 */
internal class ExternalChunks(
    private val state: MutableStateFlow<ExternalChatState>,
    private val scope: CoroutineScope,
    private val intervalMs: Long = INTERVAL_MS,
) {
    /** The key of the message [held] belongs to; null when nothing is held. */
    private var key: String? = null
    private val held = StringBuilder()
    private var timer: Job? = null

    /** How many updates of the agent's own work came ([AcpUpdate.work]): one during a prompt says the agent has read it. */
    @Volatile var heard = 0
        private set

    /**
     * True when [update] is more text of the message the transcript ends with: it's held, to be joined. False for
     * anything else, which the caller applies itself, after what was held (put in now).
     */
    @Synchronized
    fun held(update: AcpUpdate): Boolean {
        if (update.work) heard++
        val text = continuing(update)
        if (text == null) {
            flushHeld()
        } else {
            held.append(text)
            if (timer?.isActive != true) timer = scope.launch { delay(intervalMs); flush() }
        }
        return text != null
    }

    /** Puts what's held into the transcript now. */
    @Synchronized
    fun flush() = flushHeld()

    /** The transcript with everything held put in, for a save. */
    @Synchronized
    fun flushed(): ExternalTranscript {
        flushHeld()
        return state.value.transcript
    }

    /** [update]'s text when it continues the last message (as [ExternalTranscript.apply] would join it), else null. */
    private fun continuing(update: AcpUpdate): String? {
        val transcript = state.value.transcript
        val last = transcript.items.lastOrNull()
        val text = when {
            last == null || transcript.ended || (key != null && last.key != key) -> null
            update is AcpUpdate.AgentText -> update.text.takeIf { last is ExternalItem.Agent && last.messageId == update.messageId }
            update is AcpUpdate.Thought -> update.text.takeIf { last is ExternalItem.Thought }
            else -> null
        }
        if (text != null) key = last?.key
        return text
    }

    private fun flushHeld() {
        val k = key ?: return
        key = null
        if (held.isEmpty()) return
        val text = held.toString()
        held.setLength(0)
        state.update { s -> s.copy(transcript = s.transcript.appended(k, text)) }
    }

    companion object {
        /** About 15 changes a second at most, as Locus's own chats stream ([dev.locus.core.data.agent.StreamCoalescer]). */
        const val INTERVAL_MS = 66L
    }
}

/** [text] added to the end of message [key] (the agent's reply or a thought); unchanged when it's gone. */
internal fun ExternalTranscript.appended(key: String, text: String): ExternalTranscript {
    val at = items.indexOfLast { it.key == key }
    val grown = when (val item = items.getOrNull(at)) {
        is ExternalItem.Agent -> item.copy(text = item.text + text)
        is ExternalItem.Thought -> item.copy(text = item.text + text)
        else -> null
    }
    return if (grown == null) this else copy(items = items.toMutableList().also { it[at] = grown })
}
