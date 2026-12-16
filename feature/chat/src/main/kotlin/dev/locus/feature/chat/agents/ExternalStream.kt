package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem

/*
 * The normal chat's streaming pattern for an agent's chat (docs/design/unified-agent-chats.md, "One frame"): the
 * reply being written and the terminals' output change many times a second, so they travel apart from the rest of
 * the chat's state. Only the live reply and the terminal blocks read them; the transcript's rows, the header and
 * the dock see a state that doesn't change per chunk.
 */

/** The agent's reply being written now: the last item's text while a turn runs, else empty. */
internal val ExternalChatState.streamingText: String
    get() = if (working) (transcript.items.lastOrNull() as? ExternalItem.Agent)?.text.orEmpty() else ""

/**
 * This state as the screen draws it outside the live reply: the text being written left out (it arrives through
 * [streamingText]) and the terminals' live output too (read by the blocks that show it). Equal from one chunk to the
 * next, so a flow of it emits only when something else changed.
 */
internal fun ExternalChatState.forScreen(): ExternalChatState {
    val last = transcript.items.lastOrNull()
    val items = if (working && last is ExternalItem.Agent && last.text.isNotEmpty()) transcript.items.dropLast(1) + last.copy(text = "") else transcript.items
    if (items === transcript.items && terminals.isEmpty()) return this
    return copy(transcript = transcript.copy(items = items), terminals = emptyMap())
}
