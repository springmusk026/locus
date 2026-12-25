package dev.locus.core.data.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * A session's mode and config options as the user switches them ([ExternalAgentSession.setMode],
 * [ExternalAgentSession.setOption]): shown at once, back to what they were when the agent doesn't take the change.
 */
internal class ExternalSessionSwitches(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ExternalChatState>,
    /** The modes and commands that work where the agent runs, when some don't. */
    private val phoneModes: PhoneModes? = null,
) {
    /** [state] with only the modes and commands that work here. */
    fun fit(state: ExternalChatState): ExternalChatState = phoneModes?.fit(state) ?: state

    /** The command [text] is that isn't sent here ([PhoneModes.withheld]), or null. */
    fun withheld(text: String): String? = phoneModes?.withheldIn(text)

    /** [opened] in the mode that works here ([PhoneModes.settle]). */
    suspend fun settle(c: AcpClient, opened: AcpSessionStart): AcpSessionStart = phoneModes?.settle(c, opened) ?: opened

    /** The agent's [update] into the chat; one that takes [session] to a mode that doesn't work here is answered with the one that does. */
    fun take(update: AcpUpdate, c: AcpClient?, session: String?) {
        state.update { s -> s.with(update).let { if (update.shown) it else fit(it) } }
        if (update.shown || c == null || session == null) return
        val now = state.value
        val start = phoneModes?.takeIf { it.strayed(now) }?.start ?: return
        now.modeOption?.let { option(c, session, it.id, start) } ?: mode(c, session, start)
    }

    fun mode(c: AcpClient, id: String, modeId: String) {
        val before = state.value.modes ?: return
        state.update { it.copy(modes = before.with(modeId)) }
        scope.launch {
            // runCatching: whatever the agent answers short of success, the switcher goes back to the mode it was in.
            runCatching { c.setMode(id, modeId) }.exceptionOrNull()?.let { e ->
                if (e is CancellationException) throw e
                state.update { it.copy(modes = before) }
            }
        }
    }

    fun option(c: AcpClient, session: String, id: String, value: String) {
        val option = state.value.options.firstOrNull { it.id == id }?.takeIf { it.current != value } ?: return
        state.update { s -> s.copy(options = s.options.map { if (it.id == id) it.with(value) else it }) }
        scope.launch {
            // runCatching: whatever the agent answers short of success, the option goes back to what it was.
            runCatching { c.setConfigOption(session, option, value) }
                .onSuccess { after -> if (after != null) state.update { fit(it.copy(options = after)) } }
                .exceptionOrNull()?.let { e ->
                    if (e is CancellationException) throw e
                    state.update { s -> s.copy(options = s.options.map { if (it.id == id) option else it }) }
                }
        }
    }
}
