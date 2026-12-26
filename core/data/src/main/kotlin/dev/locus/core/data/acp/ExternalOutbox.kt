package dev.locus.core.data.acp

import dev.locus.core.data.agent.UndoNotes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A coding-agent chat's queue ([ExternalChatState.queue]) for its [ExternalAgentSession]: messages queued, changed,
 * taken back, steered ([steerer]), saved ([save]), and what goes when a turn ends ([turnEnded]). The session owns the
 * connection and the turn; this owns what waits for them.
 */
internal class ExternalOutbox(
    private val chatId: String,
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ExternalChatState>,
    private val store: ExternalChatStore,
    private val clock: () -> Long,
    /** Saves the transcript now: queued messages that became bubbles are saved there before the queue drops them. */
    private val persistTranscript: suspend () -> Unit = {},
    private val undoNotes: UndoNotes = UndoNotes(),
) {
    val steerer = ExternalSteerer(scope, state, clock, onChange = { save(transcript = true) }, tell = { reached, send -> undoNotes.telling(chatId, reached, send) })

    /** Stop & send: once the agent ends the turn as cancelled, the queue goes. */
    @Volatile var sendAfterStop = false
    private val saves = Mutex()

    /** Stop & send: [stop] the turn; once the agent ends it as cancelled, the queue goes. */
    fun stopAndSend(stop: () -> Unit) {
        sendAfterStop = true
        stop()
    }

    /**
     * Saves the queue as it stands now; saves go one at a time, each the latest. [transcript]: messages left the queue
     * for the transcript (sent, steered), which is saved first, so a kill between the two never loses them.
     */
    fun save(transcript: Boolean = false) {
        scope.launch { saveNow(transcript) }
    }

    suspend fun saveNow(transcript: Boolean = false) {
        saves.withLock {
            if (transcript) runCatching { persistTranscript() }
            runCatching { store.saveQueue(chatId, state.value.queue) }
        }
    }

    /** [change] made to the chat's state, then the queue saved. */
    fun change(change: (ExternalChatState) -> ExternalChatState) {
        state.update(change)
        save()
    }

    /** [change] that may drop queued messages the agent never read: what it was to be told with them ([ExternalQueued.preface]) goes with the next. */
    fun drop(change: (ExternalChatState) -> ExternalChatState) {
        var gone = emptyList<ExternalQueued>()
        state.update { s -> change(s).also { after -> gone = s.queue.filter { q -> after.queue.none { it.id == q.id } } } }
        gone.forEach { q -> q.preface?.let { undoNotes.giveBack(chatId, it) } }
        save()
    }

    /** Drops the message that wasn't sent, its bubble too; returns its text. */
    fun discardUnsent(): String? {
        val unsent = state.value.unsent ?: return null
        state.update { s -> s.copy(unsent = null, transcript = s.transcript.copy(items = s.transcript.items.filterNot { it.key in unsent.keys })) }
        unsent.preface?.let { undoNotes.giveBack(chatId, it) }
        return unsent.text
    }

    /**
     * Queues [text] (with its files) behind the turn that runs or the message that waits for the agent;
     * false when there's neither, so it goes now. Checked in the same change that queues it: a turn that ends just then
     * would leave it in the queue of an idle agent.
     */
    fun enqueue(text: String, blocks: List<AcpPromptBlock>, attachments: List<ExternalAttachment>): Boolean {
        var behind = false
        state.update { s ->
            behind = s.working || s.queued != null
            if (behind) s.enqueued(ExternalQueued(java.util.UUID.randomUUID().toString(), text, clock(), blocks, attachments)) else s
        }
        if (behind) save()
        return behind
    }

    /** Changes queued message [id] to [text]; false when it's no longer Locus's to change (it went, or was steered). */
    fun edit(id: String, text: String): Boolean {
        // Checked in the same change that makes it, so an edit never lands on a message the turn's end just sent.
        var changed = false
        drop { s -> s.edited(id, text.trim()).also { changed = it != null } ?: s }
        return changed
    }

    /** Kiro read a steered message (into the transcript), or the turn ended first (it waits with the queue). */
    fun kiro(update: AcpUpdate.Steering) {
        steerer.kiro(update)
        save(transcript = true)
    }

    /**
     * The turn ended with [stop] ([current]: on the connection that's still the chat's): settled, with its notice.
     * After end_turn (or the cancel of a Stop & send) the queue goes as the next prompt, returned; after anything else
     * it's held back for the user.
     */
    suspend fun turnEnded(stop: AcpStopReason, current: Boolean): ExternalUnsent? {
        // A steer the agent hasn't answered yet may have joined the turn: wait for its answer before deciding.
        if (current && stop in DRAINING) steerer.settle()
        val notice = noticeFor(stop)
        var next: ExternalUnsent? = null
        state.update { s ->
            val ended = s.copy(transcript = s.transcript.settle().let { t -> notice?.let { t.notice(it, stop.wire) } ?: t })
            next = null
            when {
                current && drains(s, stop) -> ended.drained(clock()).let { (after, message) -> next = message; after }
                current -> ended.copy(phase = ExternalPhase.Ready).holdQueue()
                else -> ended.holdQueue()
            }
        }
        sendAfterStop = false
        save(transcript = next != null)
        return next
    }

    /**
     * Whether the queue goes after the turn ended with [stop]. Decided with the state as it is when the turn ends
     * (after waiting for steers): Stop pressed meanwhile holds it even when the agent ended the turn on its own, and
     * only Stop & send lets it go after Stop.
     */
    private fun drains(s: ExternalChatState, stop: AcpStopReason): Boolean {
        val stopping = (s.phase as? ExternalPhase.Working)?.stopping == true
        return stop in DRAINING && (if (stopping) sendAfterStop else stop == AcpStopReason.END_TURN)
    }

    private companion object {
        /** How a turn ends when what's queued may go next: on its own, or cancelled by Stop & send. */
        val DRAINING = setOf(AcpStopReason.END_TURN, AcpStopReason.CANCELLED)

        fun noticeFor(stop: AcpStopReason): ExternalItem.Notice.Kind? = when (stop) {
            AcpStopReason.CANCELLED -> ExternalItem.Notice.Kind.STOPPED
            AcpStopReason.REFUSAL -> ExternalItem.Notice.Kind.REFUSED
            AcpStopReason.MAX_TOKENS, AcpStopReason.MAX_TURN_REQUESTS -> ExternalItem.Notice.Kind.LIMIT
            AcpStopReason.END_TURN -> null
        }
    }
}
