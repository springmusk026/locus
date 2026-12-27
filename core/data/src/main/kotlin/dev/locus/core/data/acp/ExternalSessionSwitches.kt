package dev.locus.core.data.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/**
 * A session's mode and config options as the user switches them ([ExternalAgentSession.setMode],
 * [ExternalAgentSession.setOption]): shown at once, back to what they were when the agent doesn't take the change.
 */
internal class ExternalSessionSwitches(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ExternalChatState>,
    /** The modes that work where the agent runs, when some don't. */
    private val phoneModes: PhoneModes? = null,
    /** Saves the chat, whose mode changed ([ExternalTranscript.mode]). */
    private val changed: () -> Unit = {},
) {
    /** [state] with only the modes that work here. */
    fun fit(state: ExternalChatState): ExternalChatState = phoneModes?.fit(state) ?: state

    /** [PhoneModes.reopened], until a message took it along. */
    private val untold = AtomicReference<String?>()

    /** The user's [text] as the agent gets it here ([PhoneModes.worded]), the first in a reopened session behind [untold]; a `/` command stays one. */
    fun worded(text: String): String {
        val words = phoneModes?.worded(text) ?: return text
        val note = if (words.trimStart().startsWith('/')) null else untold.getAndSet(null)
        return if (note == null) words else "$note\n\n$words"
    }

    /**
     * [opened], which continues session [previous] or is a new one, within [timeout] in the mode that works here
     * ([PhoneModes.settle]), else in none looser than the chat last showed ([ShownMode]).
     */
    suspend fun settle(c: AcpClient, opened: AcpSessionStart, previous: String?, timeout: Duration): AcpSessionStart {
        untold.set(phoneModes?.reopened.takeIf { opened.sessionId == previous })
        return withTimeoutOrNull(timeout) {
            val here = phoneModes?.settle(c, opened) ?: opened
            // In the mode that works here: nothing to compare, it asks.
            if (here !== opened) here else tightened(c, opened)
        } ?: throw AcpTimeoutException("session/set_config_option", timeout)
    }

    private suspend fun tightened(c: AcpClient, opened: AcpSessionStart): AcpSessionStart {
        val now = ExternalChatState(modes = opened.modes, options = opened.options)
        val offered = now.modeOption?.choices?.map { it.value } ?: now.modes?.available?.map { it.id }.orEmpty()
        return ShownMode.after(state.value.transcript.mode, now.modeNow, offered)?.let { opened.inMode(c, it) } ?: opened
    }

    /**
     * The mode the chat shows now is the one to come back to. Not while a session opens: what the agent says then isn't
     * the chat's yet ([settle]).
     */
    fun noted() {
        val before = state.value.transcript.mode
        state.update { s -> s.modeNow.let { if (it == null || s.connecting) s else s.copy(transcript = s.transcript.copy(mode = it)) } }
        if (state.value.transcript.mode != before) changed()
    }

    /** The agent's [update] into the chat; one that takes [session] to a mode that doesn't work here is answered with the one that does. */
    fun take(update: AcpUpdate, c: AcpClient?, session: String?) {
        state.update { s -> s.with(update).let { if (update.shown) it else fit(it) } }
        if (!update.shown) noted()
        if (update.shown || c == null || session == null) return
        val now = state.value
        val start = phoneModes?.takeIf { it.strayed(now) }?.start ?: return
        now.modeOption?.let { option(c, session, it.id, start) } ?: mode(c, session, start)
    }

    fun mode(c: AcpClient, id: String, modeId: String) {
        val before = state.value.modes ?: return
        state.update { it.copy(modes = before.with(modeId)) }
        noted()
        scope.launch {
            // runCatching: whatever the agent answers short of success, the switcher goes back to the mode it was in.
            runCatching { c.setMode(id, modeId) }.exceptionOrNull()?.let { e ->
                if (e is CancellationException) throw e
                state.update { it.copy(modes = before) }
                noted()
            }
        }
    }

    fun option(c: AcpClient, session: String, id: String, value: String) {
        val option = state.value.options.firstOrNull { it.id == id }?.takeIf { it.current != value } ?: return
        state.update { s -> s.copy(options = s.options.map { if (it.id == id) it.with(value) else it }) }
        noted()
        scope.launch {
            // runCatching: whatever the agent answers short of success, the option goes back to what it was.
            runCatching { c.setConfigOption(session, option, value) }
                .onSuccess { after ->
                    if (after != null) state.update { fit(it.copy(options = after)) }
                    noted()
                }
                .exceptionOrNull()?.let { e ->
                    if (e is CancellationException) throw e
                    state.update { s -> s.copy(options = s.options.map { if (it.id == id) option else it }) }
                    noted()
                }
        }
    }
}
