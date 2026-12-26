package dev.locus.core.data.acp

/**
 * A message the user sent while the agent worked (or while the message before it waited for the agent to start):
 * not in the transcript yet, shown as a pending bubble with Edit, Remove and Send now (docs/design/external-agents.md,
 * "Queued messages"). [blocks] are its files and pictures as they go (copied or uploaded when it was queued), and
 * [attachments] how its bubble shows them; [preface] is Locus's note that goes before it, never shown: only when it
 * went with a steer the agent took and may still clear, or in a queue saved by an earlier version (dropped unread, the note goes with the next message). Otherwise notes go with
 * the prompt itself ([dev.locus.core.data.agent.UndoNotes.telling]).
 */
data class ExternalQueued(
    val id: String,
    val text: String,
    val at: Long,
    val blocks: List<AcpPromptBlock> = emptyList(),
    val attachments: List<ExternalAttachment> = emptyList(),
    val preface: String? = null,
    val steer: Steer = Steer.LOCAL,
    /** Kiro's id for it once steered ([Steer.STEERED]): steering_injected and steering_cleared name it. */
    val messageId: String? = null,
) {
    /** Where a Send now left it. */
    enum class Steer {
        /** With Locus: it goes when the turn ends, and can still be edited or removed. */
        LOCAL,

        /** Being steered: the agent hasn't answered yet. */
        SENDING,

        /** The agent took it and reads it at its next step (Kiro): it can't be taken back. */
        STEERED,
    }

    /** What goes to the agent: the note, then the user's words. */
    val wire: String get() = listOfNotNull(preface, text.takeIf { it.isNotEmpty() }).joinToString("\n\n")
}

/** The queue's messages, in order, as one prompt: each its own bubble in [transcript] from now on, the texts joined. */
internal fun ExternalTranscript.withQueued(items: List<ExternalQueued>): Pair<ExternalTranscript, ExternalUnsent?> {
    var t = this
    val keys = items.map { q ->
        t = t.user(q.text, q.at, q.attachments)
        t.turnKey!!
    }
    val message = items.zip(keys).map { (q, key) -> ExternalUnsent(listOf(key), q.text, q.preface, q.blocks) }.reduceOrNull { a, b -> a.then(b) }
    return t to message
}

/**
 * The queue held back (Stop, an error, a refusal, the agent ending, a restart): it goes only when the user says so.
 * One whose steer is still unanswered stays so until the answer comes (the agent may have it): never sent twice.
 */
internal fun ExternalChatState.holdQueue(): ExternalChatState =
    copy(queueHeld = queue.isNotEmpty(), queue = queue.map { if (it.steer == ExternalQueued.Steer.STEERED) it.copy(steer = ExternalQueued.Steer.LOCAL, messageId = null) else it })

/** The queued messages that can go now: not those whose steer is still unanswered. */
internal val ExternalChatState.sendableQueue: List<ExternalQueued>
    get() = queue.filter { it.steer != ExternalQueued.Steer.SENDING }

/** The queue after [sendableQueue] went: the unanswered steers, held. */
internal fun ExternalChatState.afterSending(): ExternalChatState {
    val staying = queue.filter { it.steer == ExternalQueued.Steer.SENDING }
    return copy(queue = staying, queueHeld = staying.isNotEmpty())
}

/** [id] changed in the queue by [change], when it's there and still Locus's to change. */
internal fun ExternalChatState.changeQueued(id: String, change: (ExternalQueued) -> ExternalQueued?): ExternalChatState =
    copy(queue = queue.mapNotNull { if (it.id == id) change(it) else it }).let { s -> if (s.queue.isEmpty()) s.copy(queueHeld = false) else s }

/** The steered message [id] reached the agent: out of the queue, into the transcript as the user's bubble, where the turn stands. */
internal fun ExternalChatState.steered(id: String, at: Long): ExternalChatState {
    val q = queue.firstOrNull { it.id == id } ?: return this
    // Not [ExternalTranscript.user]: the turn goes on, and its plan with it.
    val t = transcript.add({ ExternalItem.User(it, q.text, at, q.attachments) }, "u")
    return copy(transcript = t, queue = queue - q).let { s -> if (s.queue.isEmpty()) s.copy(queueHeld = false) else s }
}

/** Kiro's word on steered messages ([AcpUpdate.Steering]): one read goes into the transcript, ones cleared go back to waiting for the turn's end. */
internal fun ExternalChatState.kiroSteering(update: AcpUpdate.Steering, at: Long): ExternalChatState {
    val injected = update.injected?.let { mid -> queue.firstOrNull { it.messageId == mid }?.id }
    val back = copy(queue = queue.map { if (it.messageId != null && it.messageId in update.cleared) it.copy(steer = ExternalQueued.Steer.LOCAL, messageId = null) else it })
    return injected?.let { back.steered(it, at) } ?: back
}

/**
 * The turn ended and the queue goes on ([ExternalChatState.queue], not held): its messages become the next turn, one
 * prompt, in a single state change, so the chat never looks idle between the two (no "finished" in between). One
 * Kiro took without saying it read it goes again, as the Kiro bridge does; one whose steer is still unanswered stays,
 * held, so it can't go twice. Nothing to send: the chat is ready.
 */
internal fun ExternalChatState.drained(now: Long): Pair<ExternalChatState, ExternalUnsent?> {
    val going = sendableQueue.map { it.copy(steer = ExternalQueued.Steer.LOCAL, messageId = null) }
    if (going.isEmpty() || queueHeld) return copy(phase = ExternalPhase.Ready).holdQueue() to null
    val (t, message) = transcript.withQueued(going)
    return afterSending().copy(transcript = t, phase = ExternalPhase.Working(now)) to message
}

/**
 * The waiting message ([ExternalChatState.queued]) didn't go: [outgoing] (or, for a retry or a sign-in that requeued
 * without a message of its own, the last bubble) becomes [ExternalChatState.unsent], its bubbles marked not sent.
 */
internal fun ExternalChatState.notSent(outgoing: ExternalUnsent?): ExternalChatState {
    val bubble = transcript.items.lastOrNull { it is ExternalItem.User } as ExternalItem.User?
    val kept = outgoing ?: bubble?.let { ExternalUnsent(listOf(it.key), it.text, blocks = queuedBlocks) }
    return copy(queued = null, queuedBlocks = emptyList(), unsent = kept ?: unsent, transcript = transcript.markNotSent(kept?.keys.orEmpty(), notSent = true))
}
