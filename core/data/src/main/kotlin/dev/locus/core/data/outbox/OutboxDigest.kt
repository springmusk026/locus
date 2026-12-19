package dev.locus.core.data.outbox

import dev.locus.core.database.ReachMeOutboxEntity

/**
 * What the outbox sends to one channel: a single result as it was, or several that waited for the same channel as
 * one digest, so a channel that comes back after a while gets one message rather than a burst. The text goes to the
 * user's own channel, in English like the other reach-me titles ("Weather: failed").
 */
object OutboxDigest {
    /** One message for a channel. */
    data class Message(val title: String?, val body: String)

    /** Each result's text in a digest is cut to this. */
    const val ITEM_CHARS = 600

    /** A digest's whole text stays under this, below ntfy's 4,096 bytes for most text. */
    const val BODY_CHARS = 3_500

    /** [rows] (one channel's, oldest first) as one message. */
    fun of(rows: List<ReachMeOutboxEntity>): Message {
        require(rows.isNotEmpty()) { "Nothing to send" }
        rows.singleOrNull()?.let { return Message(it.title, it.body) }
        val items = rows.sortedWith(compareBy({ it.createdAt }, { it.id })).map(::item)
        val body = StringBuilder()
        var shown = 0
        for (item in items) {
            val left = items.size - shown - 1
            // Room for this item and, unless it's the last, the line saying how many more there are.
            val reserve = if (left > 0) more(left).length + 2 else 0
            if (shown > 0 && body.length + 2 + item.length + reserve > BODY_CHARS) break
            if (shown > 0) body.append("\n\n")
            body.append(item)
            shown++
        }
        if (shown < items.size) body.append("\n\n").append(more(items.size - shown))
        return Message("Locus: ${rows.size} results", body.toString())
    }

    /** "**Weather**" over its text, cut to [ITEM_CHARS]. */
    private fun item(row: ReachMeOutboxEntity): String {
        val text = row.body.trim().let { if (it.length > ITEM_CHARS) it.take(ITEM_CHARS - 1).trimEnd() + "…" else it }
        val title = row.title?.trim()?.takeIf { it.isNotEmpty() } ?: return text
        return "**$title**\n$text"
    }

    private fun more(count: Int) = "…and $count more in Locus"
}
