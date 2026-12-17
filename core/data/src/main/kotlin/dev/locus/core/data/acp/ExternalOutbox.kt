package dev.locus.core.data.acp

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
) {
    val steerer = ExternalSteerer(scope, state, clock, onChange = ::save)

    /** Stop & send: once the agent ends the turn as cancelled, the queue goes. */
    @Volatile var sendAfterStop = false
    private val saves = Mutex()

    /** Saves the queue as it stands now; saves go one at a time, each the latest. */
    fun save() {
        scope.launch { saveNow() }
    }

    suspend fun saveNow() {
        saves.withLock { runCatching { store.saveQueue(chatId, state.value.queue) } }
    }

    /** [change] made to the chat's state, then the queue saved. */
    fun change(change: (ExternalChatState) -> ExternalChatState) {
        state.update(change)
        save()
    }

    /** Queues [text] (with its files and Locus's note) behind what runs. */
    fun enqueue(text: String, blocks: List<AcpPromptBlock>, attachments: List<ExternalAttachment>, preface: String?) =
        change { it.enqueued(ExternalQueued(java.util.UUID.randomUUID().toString(), text, clock(), blocks, attachments, preface)) }

    /** Changes queued message [id] to [text]; false when it's no longer Locus's to change (it went, or was steered). */
    fun edit(id: String, text: String): Boolean {
        // Checked in the same change that makes it, so an edit never lands on a message the turn's end just sent.
        var changed = false
        state.update { s -> s.edited(id, text.trim()).also { changed = it != null } ?: s }
        if (changed) save()
        return changed
    }

    /** Kiro read a steered message (into the transcript), or the turn ended first (it waits with the queue). */
    fun kiro(update: AcpUpdate.Steering) = change { it.kiroSteering(update, clock()) }

    /**
     * The turn ended with [stop] ([current]: on the connection that's still the chat's): settled, with its notice.
     * After end_turn (or the cancel of a Stop & send) the queue goes as the next prompt, returned; after anything else
     * it's held back for the user.
     */
    suspend fun turnEnded(stop: AcpStopReason, current: Boolean): ExternalUnsent? {
        val drain = current && (stop == AcpStopReason.END_TURN || (stop == AcpStopReason.CANCELLED && sendAfterStop))
        sendAfterStop = false
        // A steer the agent hasn't answered yet may have joined the turn: wait for its answer before deciding.
        if (drain) steerer.settle()
        val notice = noticeFor(stop)
        var next: ExternalUnsent? = null
        state.update { s ->
            val ended = s.copy(transcript = s.transcript.settle().let { t -> notice?.let { t.notice(it, stop.wire) } ?: t })
            next = null
            when {
                drain -> ended.drained(clock()).let { (after, message) -> next = message; after }
                current -> ended.copy(phase = ExternalPhase.Ready).holdQueue()
                else -> ended.holdQueue()
            }
        }
        save()
        return next
    }

    private companion object {
        fun noticeFor(stop: AcpStopReason): ExternalItem.Notice.Kind? = when (stop) {
            AcpStopReason.CANCELLED -> ExternalItem.Notice.Kind.STOPPED
            AcpStopReason.REFUSAL -> ExternalItem.Notice.Kind.REFUSED
            AcpStopReason.MAX_TOKENS, AcpStopReason.MAX_TURN_REQUESTS -> ExternalItem.Notice.Kind.LIMIT
            AcpStopReason.END_TURN -> null
        }
    }
}
