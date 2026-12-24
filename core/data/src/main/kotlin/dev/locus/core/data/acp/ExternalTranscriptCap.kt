package dev.locus.core.data.acp

import kotlinx.serialization.json.Json

/**
 * Keeps an agent chat's stored transcript small (docs/design/external-agents.md, "Storage"). The transcript is one
 * JSON value in one row, written again on each save; a long session would otherwise grow it without end.
 *
 * Two steps, both on the copy that is stored (the open chat keeps its own whole):
 * 1. Any one text of an item longer than [FIELD_CHARS] keeps its start and end around [MARKER], however recent.
 * 2. When the whole is still over [BUDGET_BYTES], the oldest items' texts go down to [OLD_CHARS] the same way, one
 *    item at a time until it fits; a diff becomes its path. The newest [RECENT_ITEMS] are left for last: only when the
 *    older ones weren't enough (big recent edits) are they shortened too, oldest of them first. No item is dropped:
 *    the user's messages are all still there, shortened at most.
 *
 * Each item shortened has its full text kept by a [Keeper] (a file in the chat's folder) and says so in
 * [ExternalItem.shortened]. An item shortened before keeps its file: its text now is the shortened one.
 */
internal object ExternalTranscriptCap {
    /**
     * Most a stored transcript should take, in UTF-8 bytes (how SQLite keeps TEXT): half of the 2 MB a row may take in
     * Android's CursorWindow, so reading it never depends on which SQLite driver reads it.
     */
    const val BUDGET_BYTES = 1_000_000L

    /** Any one text longer than this is shortened to [FIELD_KEEP] at each end. Tool output is already cut to this when it comes. */
    const val FIELD_CHARS = AcpToolContent.MAX_TEXT
    const val FIELD_KEEP = 8_000

    /** An older item's texts, when the whole is over [BUDGET_BYTES]: [OLD_KEEP] at each end. */
    const val OLD_CHARS = 2_000
    const val OLD_KEEP = 800

    /** The newest items, kept as they are for the total: what the user is most likely to scroll back to. */
    const val RECENT_ITEMS = 30

    /** Where text was taken out: language-neutral, since it's stored, and the chat says what it means. */
    const val MARKER = "\n\n[…]\n\n"

    /** Keeps the full text of item [key]; returns the file's name, or null when it couldn't be kept. */
    fun interface Keeper {
        fun keep(key: String, text: String): String?
    }

    /** The transcript as stored, and its JSON. */
    class Fitted(val transcript: ExternalTranscript, val json: String) {
        val bytes: Long get() = utf8Bytes(json)
    }

    private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    /** [transcript] within the limits above, its full texts handed to [keeper]. */
    fun fit(transcript: ExternalTranscript, keeper: Keeper): Fitted {
        val items = ArrayList<ExternalItem>(transcript.items.size)
        var changed = false
        for (item in transcript.items) {
            val capped = ItemShortening.shorten(item, FIELD_CHARS, FIELD_KEEP, diffs = false, keeper)
            changed = changed || capped !== item
            items += capped
        }
        val first = if (changed) transcript.copy(items = items.toList()) else transcript
        val json = first.encode()
        var total = utf8Bytes(json)
        if (total <= BUDGET_BYTES) return Fitted(first, json)
        // The older items first; the recent ones only when that wasn't enough.
        for (i in items.indices) {
            if (total <= BUDGET_BYTES) break
            val before = items[i]
            val after = ItemShortening.shorten(before, OLD_CHARS, OLD_KEEP, diffs = true, keeper)
            if (after !== before) {
                total += itemBytes(after) - itemBytes(before)
                items[i] = after
            }
        }
        val fitted = transcript.copy(items = items.toList())
        return Fitted(fitted, fitted.encode())
    }

    private fun itemBytes(item: ExternalItem): Long = utf8Bytes(JSON.encodeToString(ExternalItem.serializer(), item))

    /** [text]'s size in UTF-8, without encoding it. A lone surrogate counts as the 3 bytes of its replacement. */
    fun utf8Bytes(text: CharSequence): Long {
        var bytes = 0L
        var i = 0
        while (i < text.length) {
            val c = text[i]
            bytes += when {
                c.code < ONE_BYTE -> 1
                c.code < TWO_BYTES -> 2
                c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                    i++
                    PAIR_BYTES
                }
                else -> THREE_BYTES
            }
            i++
        }
        return bytes
    }

    /**
     * [text] with its middle taken out when it's longer than [limit]: [keep] characters at each end around [MARKER].
     * Never splits a surrogate pair.
     */
    fun cut(text: String, limit: Int, keep: Int): String {
        if (text.length <= limit) return text
        var head = keep
        if (text[head - 1].isHighSurrogate()) head--
        var tail = text.length - keep
        if (text[tail].isLowSurrogate()) tail++
        return text.substring(0, head) + MARKER + text.substring(tail)
    }

    private const val ONE_BYTE = 0x80
    private const val TWO_BYTES = 0x800
    private const val THREE_BYTES = 3
    private const val PAIR_BYTES = 4
}

/** One item's texts shortened ([ExternalTranscriptCap.cut]), with its full text kept; the same instance when nothing needed it. */
private object ItemShortening {
    fun shorten(item: ExternalItem, limit: Int, keep: Int, diffs: Boolean, keeper: ExternalTranscriptCap.Keeper): ExternalItem = when (item) {
        is ExternalItem.User -> if (item.text.length <= limit) item else item.copy(text = cut(item.text, limit, keep), shortened = kept(item, item.text, keeper))
        is ExternalItem.Agent -> if (item.text.length <= limit) item else item.copy(text = cut(item.text, limit, keep), shortened = kept(item, item.text, keeper))
        is ExternalItem.Thought -> if (item.text.length <= limit) item else item.copy(text = cut(item.text, limit, keep), shortened = kept(item, item.text, keeper))
        // A notice's detail is an error message: cut, with nothing worth a file.
        is ExternalItem.Notice -> if ((item.detail?.length ?: 0) <= limit) item else item.copy(detail = item.detail?.let { cut(it, limit, keep) })
        is ExternalItem.Tool -> tool(item, limit, keep, diffs, keeper)
        // The agent may still have to be given the note, whole; it's short ([HandoffNote.MAX]).
        is ExternalItem.Handoff -> item
    }

    private fun cut(text: String, limit: Int, keep: Int) = ExternalTranscriptCap.cut(text, limit, keep)

    private fun kept(item: ExternalItem, full: String, keeper: ExternalTranscriptCap.Keeper): ExternalShortened =
        item.shortened ?: ExternalShortened(keeper.keep(item.key, full))

    private fun tool(item: ExternalItem.Tool, limit: Int, keep: Int, diffs: Boolean, keeper: ExternalTranscriptCap.Keeper): ExternalItem {
        val call = item.call
        val content = joinedTexts(call.content, limit)
        val over = call.title.length > limit || (call.input?.length ?: 0) > limit || content.any { overLimit(it, limit, diffs) }
        if (!over) return item
        val short = call.copy(title = cut(call.title, limit, keep), input = call.input?.let { cut(it, limit, keep) }, content = content.map { shortened(it, limit, keep, diffs) })
        return item.copy(call = short, shortened = kept(item, fullText(call), keeper))
    }

    /** One of a call's contents shortened; a diff (when [diffs]) becomes its path, as it can't be cut and still read as one. */
    private fun shortened(c: AcpToolContent, limit: Int, keep: Int, diffs: Boolean): AcpToolContent = when (c) {
        is AcpToolContent.Text -> AcpToolContent.Text(cut(c.text, limit, keep))
        is AcpToolContent.Terminal -> c.output?.let { c.copy(output = cut(it, limit, keep)) } ?: c
        is AcpToolContent.Diff -> if (overLimit(c, limit, diffs)) AcpToolContent.Text(c.path + ExternalTranscriptCap.MARKER.trimEnd()) else c
        is AcpToolContent.File -> c
    }

    /** A call's text outputs as one when together they pass [limit], so many short outputs are shortened as one. */
    private fun joinedTexts(content: List<AcpToolContent>, limit: Int): List<AcpToolContent> {
        val texts = content.filterIsInstance<AcpToolContent.Text>()
        if (texts.size < 2 || texts.sumOf { it.text.length } <= limit) return content
        val first = content.indexOfFirst { it is AcpToolContent.Text }
        val joined = AcpToolContent.Text(texts.joinToString("\n") { it.text })
        return content.filterIndexed { i, c -> i == first || c !is AcpToolContent.Text }.map { if (it is AcpToolContent.Text) joined else it }
    }

    private fun overLimit(c: AcpToolContent, limit: Int, diffs: Boolean): Boolean = when (c) {
        is AcpToolContent.Text -> c.text.length > limit
        is AcpToolContent.Terminal -> (c.output?.length ?: 0) > limit
        is AcpToolContent.Diff -> diffs && c.newText.length + (c.oldText?.length ?: 0) > limit
        is AcpToolContent.File -> false
    }

    /** What a tool call said, whole, for its file: the title, the input, each output and each changed file's new text. */
    private fun fullText(call: AcpToolCall): String = buildList {
        add(call.title)
        call.input?.let(::add)
        call.content.forEach { c ->
            when (c) {
                is AcpToolContent.Text -> add(c.text)
                is AcpToolContent.Terminal -> c.output?.let(::add)
                is AcpToolContent.Diff -> add(c.path + "\n" + c.newText)
                is AcpToolContent.File -> Unit
            }
        }
    }.filter { it.isNotBlank() }.joinToString("\n\n")
}
