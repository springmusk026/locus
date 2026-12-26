package dev.locus.core.data.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Send now for an agent that takes steering ([ExternalSteering]): one queued message into the running turn. Whatever
 * the agent answers short of taking it leaves it queued, to go when the turn ends; a -32601 turns steering off for
 * this connection (Send now becomes Stop & send).
 */
internal class ExternalSteerer(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ExternalChatState>,
    private val clock: () -> Long,
    /** The queue changed: save it. */
    private val onChange: () -> Unit,
    /** How long the end of a turn waits for a steer still unanswered before deciding what goes next. */
    private val settleTimeout: Duration = 5.seconds,
    /** Sends with what the user undid and the agent hasn't been told, as a prompt does ([dev.locus.core.data.agent.UndoNotes.telling]). */
    private val tell: suspend (reached: (Result<AcpSteerResult>) -> Boolean, send: suspend (String?) -> AcpSteerResult) -> AcpSteerResult = { _, send -> send(null) },
) {
    private val running: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    /** Kiro messages it said it read before its answer to `_session/steer` gave Locus their id. */
    private val readEarly: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun steer(client: AcpClient, sessionId: String, item: ExternalQueued) {
        val kind = state.value.steering
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val taken = { r: Result<AcpSteerResult> -> r.getOrNull().let { it is AcpSteerResult.Injected || it is AcpSteerResult.Queued } }
            var told = item
            val result = tell(taken) { undone ->
                told = item.copy(preface = listOfNotNull(undone, item.preface).joinToString("\n\n").ifEmpty { null })
                client.steer(kind, sessionId, told.wire, item.blocks)
            }
            state.update { s ->
                // Taken but not read yet: Kiro may clear it, and then it goes again as it went, with the note.
                val kept = if (result is AcpSteerResult.Queued) s.changeQueued(item.id) { q -> q.copy(preface = told.preface) } else s
                kept.answered(item.id, result)
            }
            onChange()
        }
        // Known to the end of the turn before it's marked, so the turn's end waits for it rather than sending it too.
        running += job
        job.invokeOnCompletion { cause ->
            running -= job
            // Never answered (the session closed): it's Locus's again, so it isn't stuck as sending.
            if (cause != null) state.update { s -> s.changeQueued(item.id) { q -> if (q.steer == ExternalQueued.Steer.SENDING) q.copy(steer = ExternalQueued.Steer.LOCAL) else q } }
        }
        // Marked in the same change that checks it's still queued and the turn still runs: one the turn's end already
        // sent isn't steered as well.
        var taken = false
        state.update { s ->
            taken = s.working && s.queue.any { it.id == item.id && it.steer == ExternalQueued.Steer.LOCAL }
            if (taken) s.changeQueued(item.id) { q -> q.copy(steer = ExternalQueued.Steer.SENDING) } else s
        }
        if (taken) job.start() else job.cancel()
    }

    /** Kiro's word on steered messages; one it read before Locus knew its id is remembered for its answer. */
    fun kiro(update: AcpUpdate.Steering) {
        state.update { s ->
            val known = update.injected == null || s.queue.any { it.messageId == update.injected }
            if (!known) readEarly += update.injected.orEmpty()
            s.kiroSteering(update, clock())
        }
    }

    /** Waits (a while) for the steers still unanswered: the turn ended, and a steer the agent took mustn't go twice. */
    suspend fun settle() {
        // Started ones only: join() would start one still waiting to be marked, which may not go at all.
        withTimeoutOrNull(settleTimeout) { running.filter { it.isActive }.joinAll() }
    }

    private fun ExternalChatState.answered(id: String, result: AcpSteerResult): ExternalChatState {
        val local: (ExternalQueued) -> ExternalQueued = { it.copy(steer = ExternalQueued.Steer.LOCAL, messageId = null) }
        return when (result) {
            AcpSteerResult.Injected -> steered(id, clock())
            // Taken after the turn ended: Kiro clears it unread, so it waits with the rest.
            is AcpSteerResult.Queued -> when {
                readEarly.remove(result.messageId) -> steered(id, clock())
                else -> changeQueued(id) { if (working) it.copy(steer = ExternalQueued.Steer.STEERED, messageId = result.messageId) else local(it) }
            }
            AcpSteerResult.Unsupported -> copy(steering = ExternalSteering.NONE).changeQueued(id, local)
            AcpSteerResult.NotTaken -> changeQueued(id, local)
        }
    }
}
