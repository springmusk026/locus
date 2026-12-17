package dev.locus.core.data.acp

// What the user does to a coding-agent chat's queue ([ExternalChatState.queue]), as changes of the chat's state:
// made in one StateFlow update each, so none of them lands on a message the end of a turn just sent.

/** [queued] at the end of the queue, which goes when the turn ends (a new message lifts a hold: the user is sending again). */
internal fun ExternalChatState.enqueued(queued: ExternalQueued): ExternalChatState = copy(queue = queue + queued, queueHeld = false)

/**
 * A message sent with nothing running: the one that wasn't sent first, then the queue held back, then [own] (made with
 * the key its bubble gets); every bubble in the transcript, and what goes to the agent, all of them as one.
 */
internal fun ExternalChatState.sending(text: String, at: Long, attachments: List<ExternalAttachment>, own: (String?) -> ExternalUnsent): Pair<ExternalChatState, ExternalUnsent> {
    val (held, waiting) = transcript.markNotSent(unsent?.keys.orEmpty(), notSent = false).withQueued(queue)
    val t = held.user(text, at, attachments)
    val message = listOfNotNull(unsent, waiting, own(t.turnKey)).reduce { a, b -> a.then(b) }
    return copy(transcript = t, failed = null, unsent = null, queue = emptyList(), queueHeld = false) to message
}

/** The message that wasn't sent and the queue held back, sent again: their bubbles marked sent, all of them as one. */
internal fun ExternalChatState.resending(): Pair<ExternalChatState, ExternalUnsent?> {
    val (t, waiting) = transcript.markNotSent(unsent?.keys.orEmpty(), notSent = false).withQueued(queue)
    val message = listOfNotNull(unsent, waiting).reduceOrNull { a, b -> a.then(b) }
    return copy(unsent = null, transcript = t, queue = emptyList(), queueHeld = false) to message
}

/** Queued message [id] with [words] (gone when they and its files are empty); null when it's no longer Locus's to change. */
internal fun ExternalChatState.edited(id: String, words: String): ExternalChatState? =
    if (queue.none { it.id == id && it.steer == ExternalQueued.Steer.LOCAL }) null else changeQueued(id) { q -> q.copy(text = words).takeIf { words.isNotEmpty() || q.blocks.isNotEmpty() } }

/** Queued message [id] taken back, while it's still Locus's. */
internal fun ExternalChatState.removed(id: String): ExternalChatState = changeQueued(id) { q -> q.takeIf { it.steer != ExternalQueued.Steer.LOCAL } }

/** Every queued message that's still Locus's dropped. */
internal fun ExternalChatState.discarded(): ExternalChatState =
    copy(queue = queue.filter { it.steer != ExternalQueued.Steer.LOCAL }).let { it.copy(queueHeld = it.queueHeld && it.queue.isNotEmpty()) }

/** The message waiting for the session with the queue after it: their bubbles join its, and what goes, all of them as one. */
internal fun ExternalChatState.withWaiting(): Pair<ExternalChatState, ExternalUnsent?> {
    val (t, waiting) = transcript.withQueued(queue)
    return copy(queued = null, queuedBlocks = emptyList(), transcript = t, queue = emptyList(), queueHeld = false) to waiting
}

/** Whether Send now can act on [id]: a turn runs and it's still Locus's. */
internal fun ExternalChatState.sendable(id: String): ExternalQueued? = queue.firstOrNull { it.id == id && it.steer == ExternalQueued.Steer.LOCAL }?.takeIf { working }
