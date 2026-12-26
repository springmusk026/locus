package dev.locus.core.data.acp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * A session's side of "Continue on…" ([AgentMoves]). [pressStop] is the chat's Stop, [program] what its agent runs as on a
 * machine now, and [end] closes the session's agent.
 */
// What the session has for it, handed over once, where the session is made.
@Suppress("LongParameterList")
internal class SessionMove(
    private val chatId: String,
    private val where: ExternalWhere,
    private val launcher: ExternalLauncher,
    private val state: MutableStateFlow<ExternalChatState>,
    private val saver: ExternalSaver,
    private val chunks: ExternalChunks,
    private val reconnect: ExternalReconnect,
    private val kept: ExternalKept,
    private val sends: SendGate,
    private val grace: Duration,
    private val pressStop: () -> Unit,
    private val program: () -> RemoteProgram?,
    private val end: suspend () -> Unit,
) {
    /** The chat is going on elsewhere: its agent doesn't start here meanwhile. */
    @Volatile var active = false
        private set

    /** [message] isn't sent, and says so, when the chat goes on elsewhere now, or did since the message was made. */
    fun keeps(message: ExternalUnsent): Boolean {
        if (!active && !sends.late) return false
        state.update { it.notSent(message) }
        saver.soon()
        return true
    }

    /**
     * Stops the agent: a running turn as Stop does, then its program. True once nothing of it runs any more, false when
     * some of it still does; throws when the machine can't say, or a message is still going ([SendsGoing]): its files
     * upload to the old place, and the note doesn't have it. Until [ended] nothing starts the agent.
     */
    suspend fun stop(): Boolean {
        active = true
        if (sends.busy) throw SendsGoing()
        if (state.value.working) {
            pressStop()
            withTimeoutOrNull(grace * 2) { state.first { !it.working } }
        }
        val last = program() ?: reconnect.left
        reconnect.halt()
        end()
        // A run from before, to be stopped now, or as soon as the machine can be reached.
        kept.take()?.let { launcher.stopKept(chatId, it, where) }
        val machine = where as? ExternalWhere.Ssh
        return machine == null || launcher.stopAll(chatId, last, machine)
    }

    /**
     * The move is over. With [other], the item that says where the work went on goes in the transcript once [save] has
     * stored it with the new chat, no other save in between; without, it failed and the chat is as it was.
     */
    suspend fun ended(other: ExternalItem.Handoff? = null, save: suspend (ExternalTranscript) -> Unit = {}) {
        try {
            if (other != null) {
                saver.alone {
                    val item = { t: ExternalTranscript -> t.add({ other.copy(key = it) }, "m") }
                    save(item(chunks.flushed()).copy(kept = 0))
                    state.update { it.copy(transcript = item(it.transcript)) }
                    sends.wentOn()
                }
            }
        } finally {
            active = false
        }
    }
}

/** A message of the chat is still on its way to the agent, its files being copied or uploaded: the chat can't go on elsewhere now. */
internal class SendsGoing : Exception()
