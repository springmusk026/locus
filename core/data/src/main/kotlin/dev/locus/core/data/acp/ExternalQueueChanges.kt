package dev.locus.core.data.acp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

// What the user does to a coding-agent chat's queue ([ExternalChatState.queue]), as changes of the chat's state:
// made in one StateFlow update each, so none of them lands on a message the end of a turn just sent.

/**
 * [queued] at the end of the queue, which goes when the turn ends (a new message lifts a hold: the user is sending again,
 * and it closes the banner of a turn the connection dropped in).
 */
internal fun ExternalChatState.enqueued(queued: ExternalQueued): ExternalChatState = copy(queue = queue + queued, queueHeld = false, cutOff = null)

/**
 * A message sent with nothing running: the one that wasn't sent first, then the queue held back, then [own] (made with
 * the key its bubble gets); every bubble in the transcript, and what goes to the agent, all of them as one. Like any new
 * message it closes the banner of a turn the connection dropped in.
 */
internal fun ExternalChatState.sending(text: String, at: Long, attachments: List<ExternalAttachment>, own: (String?) -> ExternalUnsent): Pair<ExternalChatState, ExternalUnsent> {
    val (held, waiting) = transcript.markNotSent(unsent?.keys.orEmpty(), notSent = false).withQueued(sendableQueue)
    val t = held.user(text, at, attachments)
    val message = listOfNotNull(unsent, waiting, own(t.turnKey)).reduce { a, b -> a.then(b) }
    return afterSending().copy(transcript = t, failed = null, unsent = null, cutOff = null) to message
}

/** The message that wasn't sent and the queue held back, sent again: their bubbles marked sent, all of them as one. */
internal fun ExternalChatState.resending(): Pair<ExternalChatState, ExternalUnsent?> {
    val (t, waiting) = transcript.markNotSent(unsent?.keys.orEmpty(), notSent = false).withQueued(sendableQueue)
    val message = listOfNotNull(unsent, waiting).reduceOrNull { a, b -> a.then(b) }
    return afterSending().copy(unsent = null, transcript = t) to message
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
    val (t, waiting) = transcript.withQueued(sendableQueue)
    return afterSending().copy(queued = null, queuedBlocks = emptyList(), transcript = t) to waiting
}

/** What [takeWaiting] took: the prompt with its files, and the queue that [joined] the message that waited. */
internal data class ExternalWaiting(val prompt: String, val blocks: List<AcpPromptBlock>, val joined: ExternalUnsent?)

/**
 * Takes the message waiting for the session with the queue after it ([withWaiting]), its turn started in the same change:
 * null when none waits, the session isn't open, or another caller took it.
 */
internal fun MutableStateFlow<ExternalChatState>.takeWaiting(clock: () -> Long): ExternalWaiting? {
    var taken: ExternalWaiting? = null
    update { s ->
        val first = s.queued?.takeIf { s.phase == ExternalPhase.Ready }
        val (after, joined) = if (first == null) s to null else s.withWaiting()
        taken = first?.let { ExternalWaiting(listOfNotNull(it, joined?.wire).filter(String::isNotEmpty).joinToString("\n\n"), s.queuedBlocks + joined?.blocks.orEmpty(), joined) }
        if (first == null) s else after.copy(phase = ExternalPhase.Working(clock()))
    }
    return taken
}

/** Whether Send now can act on [id]: a turn runs and it's still Locus's. */
internal fun ExternalChatState.sendable(id: String): ExternalQueued? = queue.firstOrNull { it.id == id && it.steer == ExternalQueued.Steer.LOCAL }?.takeIf { working }

/**
 * The queue that went as [message] got no answer at all before the agent ended (nothing of the agent's after its last bubble): its
 * bubbles marked not sent, and it waits with any message before it that didn't go either.
 */
internal fun ExternalChatState.unanswered(message: ExternalUnsent): ExternalChatState {
    val at = message.keys.lastOrNull()?.let { last -> transcript.items.indexOfFirst { it.key == last } } ?: -1
    // Only Locus's notes after it (the agent ended), nothing from the agent.
    val answered = at < 0 || transcript.items.drop(at + 1).any { it !is ExternalItem.Notice && it !is ExternalItem.Handoff }
    return if (answered) this else copy(transcript = transcript.markNotSent(message.keys, notSent = true), unsent = unsent?.then(message) ?: message)
}

/** The agent answered the prompt with [failure]: its words in the transcript and Retry; the queue waits for the user. */
internal fun ExternalChatState.failedWith(failure: ExternalFailure): ExternalChatState =
    copy(transcript = transcript.settle().notice(ExternalItem.Notice.Kind.FAILED, failure.message.ifBlank { null }), phase = ExternalPhase.Ready, failed = failure).holdQueue()

/**
 * The user's message [text] is a review command that isn't sent ([PhoneModes.withheld]): its bubble, and why. The turn that
 * may be running, the queue and the plan stay as they are.
 */
internal fun ExternalChatState.reviewNotSent(text: String, at: Long, attachments: List<ExternalAttachment>): ExternalChatState =
    copy(transcript = transcript.add({ ExternalItem.User(it, text, at, attachments) }, "u").notice(ExternalItem.Notice.Kind.REVIEW_NOT_SENT))
