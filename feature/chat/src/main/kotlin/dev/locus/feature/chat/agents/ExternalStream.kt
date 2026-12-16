package dev.locus.feature.chat.agents

import androidx.compose.runtime.Immutable
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalTerminalView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/*
 * The normal chat's streaming pattern for an agent's chat (docs/design/unified-agent-chats.md, "One frame"): the
 * reply being written, the thought being written, running tool calls' output and the terminals' output change many
 * times a second, so they travel apart from the rest of the chat's state. Only the parts that show them read them;
 * the transcript's rows, the header and the dock see a state that doesn't change per chunk.
 */

/** The agent's reply being written now: the last item's text while a turn runs, else empty. */
internal val ExternalChatState.streamingText: String
    get() = if (working) (transcript.items.lastOrNull() as? ExternalItem.Agent)?.text.orEmpty() else ""

/**
 * The steps being written while a turn runs, apart from [forScreen]: the thought being written ([thoughtKey], its
 * [thought]) and each running tool call as it stands ([tools], by item key), its output growing.
 */
@Immutable
internal data class ExternalLiveSteps(val thoughtKey: String? = null, val thought: String = "", val tools: Map<String, AcpToolCall> = emptyMap()) {
    /** [item]'s call as it stands now: the live one while it runs, else [item]'s own. */
    fun call(item: ExternalItem.Tool): AcpToolCall = tools[item.key] ?: item.call

    /** [item]'s text as it stands now. */
    fun text(item: ExternalItem.Thought): String = if (item.key == thoughtKey) thought else item.text
}

internal val ExternalChatState.liveSteps: ExternalLiveSteps
    get() {
        if (!working) return NONE
        val thought = transcript.items.lastOrNull() as? ExternalItem.Thought
        val tools = transcript.items.filterIsInstance<ExternalItem.Tool>().filter { it.call.status.running }.associate { it.key to it.call }
        return if (thought == null && tools.isEmpty()) NONE else ExternalLiveSteps(thought?.key, thought?.text.orEmpty(), tools)
    }

private val NONE = ExternalLiveSteps()

/**
 * This state as the screen draws it outside the live parts: the reply and the thought being written left out (they
 * arrive through [streamingText] and [liveSteps]), running tool calls without their growing output and input, and
 * the terminals' live output too (read by the blocks that show it). Equal from one chunk to the next, so a flow of it
 * emits only when something else changed: a step added, a tool's status.
 */
internal fun ExternalChatState.forScreen(): ExternalChatState {
    if (!working && terminals.isEmpty()) return this
    val last = transcript.items.lastOrNull()
    val items = if (!working) {
        transcript.items
    } else {
        transcript.items.map { item ->
            when {
                item === last && item is ExternalItem.Agent && item.text.isNotEmpty() -> item.copy(text = "")
                item === last && item is ExternalItem.Thought && item.text.isNotEmpty() -> item.copy(text = "")
                item is ExternalItem.Tool && item.call.status.running -> item.copy(call = item.call.copy(content = emptyList(), input = null))
                else -> item
            }
        }
    }
    return copy(transcript = transcript.copy(items = items), terminals = emptyMap())
}

/** How much is written live, for the list to follow it. */
internal val ExternalLiveSteps.size: Int
    get() = thought.length + tools.values.sumOf { c -> c.input.orEmpty().length + c.content.sumOf { (it as? AcpToolContent.Text)?.text?.length ?: 1 } }

/**
 * The chat's state split for the screen, as [ExternalChatViewModel] serves it: [screen] changes only when a row does,
 * and each live part has its own flow, read only where it shows.
 */
internal class ExternalScreenFlows(state: Flow<ExternalChatState>, scope: CoroutineScope) {
    val screen: StateFlow<ExternalChatState> = state.map { it.forScreen() }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, ExternalChatState())

    /** The reply being written: only the live reply reads it. */
    val streamed: StateFlow<String> = state.map { it.streamingText }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, "")

    /** The thought being written and running tool calls' output: only their rows read them. */
    val liveSteps: StateFlow<ExternalLiveSteps> = state.map { it.liveSteps }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, ExternalLiveSteps())

    /** The agent's terminals' live output: only the terminal blocks read it. */
    val terminals: StateFlow<Map<String, ExternalTerminalView>> = state.map { it.terminals }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, emptyMap())
}
