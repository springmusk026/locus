package dev.locus.feature.chat

import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt

/** Where the receipts of the runs that ended in one turn show. */
internal class TurnReceipts(
    /** The run that heads the turn's changed files. */
    val onCard: ChatItem.Receipt?,
    /** The run the reply finished, for its details and, for a plain answer, its one fact. */
    val onReply: TaskReceipt?,
    /** The reply's run has its result under it. */
    val resultBelow: Boolean,
    /** The receipts before the turn's last, and the last. */
    val earlier: List<ChatItem.Receipt>,
    val last: List<ChatItem.Receipt>,
)

/**
 * The turn's last run is its result: at the top of the changed files when there are some, a row of its own when it only
 * ran checks, or changed its files in an earlier part of the chat (a message sent while it ran starts a new one). [files]:
 * all that each run changed, whatever part they stand under. A run that finished with a reply and did neither stays one
 * quiet fact beside the reply.
 */
internal fun turnReceipts(ended: List<TaskReceipt>, hasReply: Boolean, hasFiles: Boolean, files: (TaskReceipt) -> List<TrackedChange>): TurnReceipts {
    val last = ended.lastOrNull()
    val onReply = ended.lastOrNull { it.outcome == TaskOutcome.DONE }?.takeIf { hasReply }
    val result = last != null && (hasFiles || last.didWork || files(last).isNotEmpty())
    val items = ended.mapIndexed { i, r ->
        val elsewhere = if (r === last && result) hasFiles else r === onReply
        ChatItem.Receipt("receipt:${r.taskId}", r, attached = elsewhere, files = files(r), asResult = r === last && result, testedBefore = ended.take(i).any { it.checks.isNotEmpty() || it.checksUnknown })
    }
    return TurnReceipts(
        onCard = items.lastOrNull()?.takeIf { hasFiles },
        onReply = onReply,
        resultBelow = result && onReply === last,
        earlier = items.dropLast(1),
        last = items.takeLast(1),
    )
}

/** The run changed files or ran checks: it has a result to show, not only an answer. */
internal val TaskReceipt.didWork: Boolean get() = files > 0 || checks.isNotEmpty() || workflow?.checks?.isNotEmpty() == true

/** Only the latest run's result is [ChatItem.Receipt.current]: a message after it makes it history. */
internal fun List<ChatItem>.markEarlierResults(): List<ChatItem> {
    val lastAsk = indexOfLast { it is ChatItem.User && !it.midTask }
    return mapIndexed { i, item ->
        when {
            i > lastAsk -> item
            item is ChatItem.Receipt -> item.copy(current = false)
            item is ChatItem.Changes && item.result != null -> item.copy(result = item.result.copy(current = false))
            else -> item
        }
    }
}
