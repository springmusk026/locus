package dev.locus.core.agent

import dev.locus.core.model.QuoteOrigin

/**
 * The user's own chats read back with `chat_history_read` or found with `chat_history_search` (docs/design/taint.md,
 * "Earlier chats"). A chat's text counts for what the chat itself had read ([QuotedReplies.originOf]): nothing, only the
 * workspace's own output, or outside content. In the last two cases it comes back marked, so the run that reads it is
 * tainted as that chat was, and no more.
 */
object EarlierChats {
    /** The taint source a marked chat adds ([Taint.sourceName]). */
    const val SOURCE = "an earlier chat"

    internal val TOOLS = setOf("chat_history_read", "chat_history_search")

    private val LOCAL_NOTE = UntrustedContent.note("from a chat with the user that had read the workspace's own output")
    private val OUTSIDE_NOTE = UntrustedContent.note("from a chat with the user that had read outside content")

    /** [text] from a chat that had read [origin], as the model gets it. */
    fun marked(text: String, origin: QuoteOrigin): String = when (origin) {
        QuoteOrigin.NONE -> text
        QuoteOrigin.LOCAL -> UntrustedContent.wrap(text, LOCAL_NOTE)
        QuoteOrigin.OUTSIDE -> UntrustedContent.wrap(text, OUTSIDE_NOTE)
    }

    /** Whether [content], a result of one of [TOOLS], is marked only for the workspace's own output. */
    internal fun isLocal(content: String): Boolean = noteOf(content).startsWith(LOCAL_NOTE)

    /** Whether [content] ends with the user's own marked chats (an imported chat has another note). */
    internal fun isOwn(content: String): Boolean = noteOf(content).let { it.startsWith(OUTSIDE_NOTE) || it.startsWith(LOCAL_NOTE) }

    /** What follows the last closing marker: Locus's own words, which nothing inside the markers can write. */
    private fun noteOf(content: String): String = content.substringAfterLast(UntrustedContent.CLOSE, "").trimStart()
}
