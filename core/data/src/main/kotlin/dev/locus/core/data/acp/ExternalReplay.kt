package dev.locus.core.data.acp

/**
 * A session/load replay being built into a transcript ([ExternalTranscript.history]), apart from the chat's state. A
 * run of text chunks of one message (the agent's, with one message id, the user's, or a thought) is joined before it
 * is applied: chunks of one message are joined in the transcript anyway, so the result is the same, and a long
 * history costs one transcript step per message instead of one per chunk.
 */
internal class ExternalReplay {
    private var transcript = ExternalTranscript()

    /** The run of chunks being joined: its first update, and the text so far. */
    private var run: AcpUpdate? = null
    private val text = StringBuilder()

    /** Updates taken so far, for the replay's timing line. */
    var updates = 0
        private set

    fun add(update: AcpUpdate) {
        updates++
        val open = run
        if (open != null && continues(open, update)) {
            text.append(textOf(update))
            return
        }
        flush()
        if (textOf(update) != null) {
            run = update
            text.append(textOf(update))
        } else {
            transcript = transcript.history(update)
        }
    }

    /** The transcript replayed so far. */
    fun result(): ExternalTranscript {
        flush()
        return transcript
    }

    private fun flush() {
        val open = run ?: return
        val joined = text.toString()
        transcript = transcript.history(
            when (open) {
                is AcpUpdate.AgentText -> open.copy(text = joined)
                is AcpUpdate.UserText -> open.copy(text = joined)
                is AcpUpdate.Thought -> open.copy(text = joined)
                else -> open
            },
        )
        run = null
        text.setLength(0)
    }

    private companion object {
        fun textOf(update: AcpUpdate): String? = when (update) {
            is AcpUpdate.AgentText -> update.text
            is AcpUpdate.UserText -> update.text
            is AcpUpdate.Thought -> update.text
            else -> null
        }

        /** [next] is more of [open]'s message: the same kind, and for the agent's text the same message id. */
        fun continues(open: AcpUpdate, next: AcpUpdate): Boolean = when (open) {
            is AcpUpdate.AgentText -> next is AcpUpdate.AgentText && next.messageId == open.messageId
            is AcpUpdate.UserText -> next is AcpUpdate.UserText
            is AcpUpdate.Thought -> next is AcpUpdate.Thought
            else -> false
        }
    }
}
