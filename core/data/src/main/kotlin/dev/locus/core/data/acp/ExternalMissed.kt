package dev.locus.core.data.acp

/**
 * This transcript with what the agent did of its last turn while the connection was down, from [replay] (the session as
 * session/load replays it after a reconnect, [ExternalReplay]; docs/design/external-agents.md, "When the SSH connection
 * drops"). Pure: the same two transcripts always give the same result, and applying the same replay again changes
 * nothing.
 *
 * - The anchor is the replay's last user message whose text (blanks squeezed) contains the text of this transcript's
 *   last sent user message, or for one without text (pictures only) the replay's last user message. Without one,
 *   nothing is added; nor when it is an earlier message with the same words ("continue"), because the last one never
 *   reached the agent ([answersEarlier]).
 * - The replay's items after the anchor are matched with this transcript's items after its last user message: a tool
 *   call by its id, updated in place (one settled as failed here takes the replay's status, title and content); the
 *   agent's text by its message id or its text; a replayed text that starts with the last text here (it was cut while
 *   it streamed) replaces it in place; one contained in the text here (joined or split another way) is skipped.
 * - What comes after the last match is added at the end, in order, with keys of its own: never a user message, and
 *   never a thought or a text already here. When the turn here has items of the agent's and none matches, only the
 *   replayed texts not already here are added.
 * - Only that turn: what follows a later user message in the replay is left out.
 *
 * No item here is ever removed or moved.
 */
fun ExternalTranscript.withMissed(replay: ExternalTranscript): ExternalTranscript {
    val sentAt = items.indexOfLast { it is ExternalItem.User && !it.notSent }
    val words = (items.getOrNull(sentAt) as ExternalItem.User?)?.let { squeezed(it.text) }
    // Where that turn starts in the replay: the last user message with its words.
    val anchor = if (words == null) -1 else replay.items.indexOfLast { it is ExternalItem.User && (words.isEmpty() || words in squeezed(it.text)) }
    val turn = { from: List<ExternalItem> -> from.filter { it !is ExternalItem.User && it !is ExternalItem.Notice && it !is ExternalItem.Handoff } }
    // That turn only: a later message in the replay (another client's) and its answer aren't part of it.
    val tail = turn(replay.items.drop(anchor + 1).takeWhile { it !is ExternalItem.User })
    return if (anchor < 0 || answersEarlier(tail, items.take(sentAt), words.orEmpty(), replay)) this else merged(tail, turn(items.drop(sentAt + 1)))
}

/**
 * Whether the replayed turn [tail] answers an earlier message with the same [words], not the last one: the replay has
 * fewer messages with them than were sent here, and what follows was here before the last message was sent ([before]).
 */
private fun ExternalTranscript.answersEarlier(tail: List<ExternalItem>, before: List<ExternalItem>, words: String, replay: ExternalTranscript): Boolean {
    val asked = { t: ExternalTranscript -> t.items.count { it is ExternalItem.User && !it.notSent && words in squeezed(it.text) } }
    val calls = before.filterIsInstance<ExternalItem.Tool>().map { it.call.id }.toSet()
    val texts = before.filterIsInstance<ExternalItem.Agent>()
    return asked(replay) < asked(this) && tail.any { (it is ExternalItem.Tool && it.call.id in calls) || (it is ExternalItem.Agent && contained(squeezed(it.text), texts)) }
}

/** This transcript with the replayed turn [tail] matched against the turn here ([local]), and what came after the last match added. */
private fun ExternalTranscript.merged(tail: List<ExternalItem>, local: List<ExternalItem>): ExternalTranscript {
    var merged = this
    var lastMatch = -1
    tail.forEachIndexed { i, item ->
        merged.matched(item, local)?.let { after ->
            merged = after
            lastMatch = i
        }
    }
    val onlyTexts = local.isNotEmpty() && lastMatch < 0
    return tail.drop(lastMatch + 1).fold(merged) { t, item ->
        val known = item is ExternalItem.Thought && local.any { it is ExternalItem.Thought && squeezed(item.text) in squeezed(it.text) }
        if (known || (onlyTexts && item !is ExternalItem.Agent)) t else t.added(item)
    }
}

/**
 * This transcript with replayed [item] matched against [local] (the turn's items here): a tool call updated in place, or
 * the last text completed in place, or as it is when the item is here already; null when it matches nothing here.
 */
private fun ExternalTranscript.matched(item: ExternalItem, local: List<ExternalItem>): ExternalTranscript? = when (item) {
    is ExternalItem.Tool -> local.lastOrNull { it is ExternalItem.Tool && it.call.id == item.call.id }?.let { here ->
        replaced(here.key) { (it as ExternalItem.Tool).withReplayed(item.call) }
    }
    is ExternalItem.Agent -> matchedText(item, local.filterIsInstance<ExternalItem.Agent>())
    is ExternalItem.Thought -> matchedThought(item, local.filterIsInstance<ExternalItem.Thought>())
    else -> null
}

private fun ExternalTranscript.matchedThought(item: ExternalItem.Thought, thoughts: List<ExternalItem.Thought>): ExternalTranscript? {
    val text = squeezed(item.text)
    val last = thoughts.lastOrNull()
    return when {
        last != null && completes(text, squeezed(last.text)) -> replaced(last.key) { (it as ExternalItem.Thought).copy(text = item.text) }
        thoughts.any { text in squeezed(it.text) } -> this
        else -> null
    }
}

private fun ExternalTranscript.matchedText(item: ExternalItem.Agent, agents: List<ExternalItem.Agent>): ExternalTranscript? {
    val text = squeezed(item.text)
    val same = agents.firstOrNull { (item.messageId != null && it.messageId == item.messageId) || squeezed(it.text) == text }
    val last = agents.lastOrNull()
    // Cut while it streamed: the last text here is how the replayed one starts.
    val completes = last != null && completes(text, squeezed(last.text)) && (same == null || same === last)
    return when {
        completes && last != null -> replaced(last.key) { (it as ExternalItem.Agent).copy(text = item.text) }
        same != null || contained(text, agents) -> this
        else -> null
    }
}

/** Whether replayed [text] is [here] and more: the end of it didn't come before the drop. */
private fun completes(text: String, here: String): Boolean = here.isNotEmpty() && text != here && text.startsWith(here)

/** Whether replayed [text] is in the texts here, one of them or all of them joined (split another way). */
private fun contained(text: String, agents: List<ExternalItem.Agent>): Boolean =
    text.isNotEmpty() && (agents.any { text in squeezed(it.text) } || text in squeezed(agents.joinToString(" ") { it.text }))

private fun ExternalTranscript.replaced(key: String, change: (ExternalItem) -> ExternalItem): ExternalTranscript =
    copy(items = items.map { if (it.key == key) change(it) else it })

/** [item] from the replay at the end, with a key of this transcript's own. */
private fun ExternalTranscript.added(item: ExternalItem): ExternalTranscript = when (item) {
    is ExternalItem.Agent -> add({ item.copy(key = it) }, "a")
    is ExternalItem.Thought -> add({ item.copy(key = it) }, "t")
    is ExternalItem.Tool -> add({ item.copy(key = it) }, "c")
    else -> this
}

private val BLANKS = Regex("\\s+")

private fun squeezed(text: String): String = text.trim().replace(BLANKS, " ")
