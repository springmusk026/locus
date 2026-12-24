package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalShortened
import dev.locus.feature.chat.ChatItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * An agent chat's transcript for an export (#677): [exportItems] with each item shortened for storage
 * ([ExternalItem.shortened]) given its full text back from its file ([fullText], read on [Dispatchers.IO]), so a
 * shared or exported chat says everything that was said. Where the file is gone (kept by an older version, a restored
 * backup) the shortened text stays, with [notKept] after it, so the reader knows text is missing. Both the chat's
 * own Share and All chats' export make their files from this.
 */
internal suspend fun fullExportItems(
    items: List<ExternalItem>,
    /** The localized note after a shortened text whose full text is gone. */
    notKept: String,
    /** The reply being written, as [exportItems] takes it. */
    streaming: String = "",
    fullText: suspend (ExternalItem) -> File?,
): List<ChatItem> {
    if (items.none { it.shortened != null }) return exportItems(items, streaming)
    val whole = withContext(Dispatchers.IO) {
        items.map { item -> if (!exportsCut(item)) item else wholeItem(item, readFull(fullText(item)), notKept) }
    }
    return exportItems(whole, streaming)
}

/**
 * Whether [item] was shortened in a part the export shows, so its file is worth reading: a message's text, or a tool
 * call's title (a call's file also holds its input and output, often large, which the export leaves out).
 */
private fun exportsCut(item: ExternalItem): Boolean = item.shortened != null && when (item) {
    is ExternalItem.User, is ExternalItem.Agent -> true
    is ExternalItem.Tool -> ExternalShortened.MARKER in item.call.title
    is ExternalItem.Thought, is ExternalItem.Notice, is ExternalItem.Handoff -> false
}

/** [file]'s text, or null when there is none or it can't be read. */
private fun readFull(file: File?): String? = try {
    file?.readText()
} catch (_: IOException) {
    null
}

/**
 * [item] with its exported text whole again: a message's text is its file's ([full]). A tool call's file holds its
 * title, input and output together, and only its title is exported, so the title is found in it. Thoughts and
 * notices aren't exported.
 */
private fun wholeItem(item: ExternalItem, full: String?, notKept: String): ExternalItem = when (item) {
    is ExternalItem.User -> item.copy(text = full ?: noted(item.text, notKept))
    is ExternalItem.Agent -> item.copy(text = full ?: noted(item.text, notKept))
    is ExternalItem.Tool -> {
        val title = item.call.title
        // A title kept whole (only the output was shortened) is exported as it is.
        if (ExternalShortened.MARKER !in title) {
            item
        } else {
            // A file that doesn't fit the title (it can't be told apart) leaves it as it is, without the note: the file is there.
            item.copy(call = item.call.copy(title = full?.let { wholeTitle(title, it) ?: title } ?: noted(title, notKept)))
        }
    }
    is ExternalItem.Thought, is ExternalItem.Notice, is ExternalItem.Handoff -> item
}

private fun noted(text: String, notKept: String): String = text + "\n\n" + notKept

/**
 * The whole of [title], shortened around [ExternalShortened.MARKER], from its call's [full] text, which starts with
 * it: from the kept start through the kept end. The call's file puts the next part (the input, the outputs) after the
 * title with a blank line, or ends with it, so the kept end is the first place after the start where the tail is
 * followed by that (the tail's text may also occur earlier, in the part that was cut out). Null when [full] doesn't fit.
 */
private fun wholeTitle(title: String, full: String): String? {
    val at = title.indexOf(ExternalShortened.MARKER)
    val tail = title.substring(at + ExternalShortened.MARKER.length)
    val fits = at >= 0 && full.startsWith(title.substring(0, at))
    // The first copy of the tail after the start that ends the title; the others are inside the cut-out part.
    val ends = generateSequence(full.indexOf(tail, at)) { full.indexOf(tail, it + 1) }.takeWhile { it >= 0 }.map { it + tail.length }
    val end = if (fits) ends.firstOrNull { it == full.length || full.startsWith(TITLE_END, it) } else null
    return end?.let { full.substring(0, it) }
}

/** What follows a tool call's title in its file when more follows it. */
private const val TITLE_END = "\n\n"
