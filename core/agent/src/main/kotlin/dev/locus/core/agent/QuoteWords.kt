package dev.locus.core.agent

import dev.locus.core.model.QuotedPassage

/**
 * What a message with quoted passages says in the user's own words (docs/design/quote-reply.md, "What the model
 * receives"). Apart from [QuotedReplies] because the words are the user's: they stay the message's text, where the
 * queue, an edit, a search and a summary read them.
 */
object QuoteWords {
    /**
     * The user's words for a message with [quotes] and the box's [box]: each comment on a line of its own, `[n] comment`
     * when the message has more than one passage ([total]; the first of [quotes] is number [first]), then the box. A
     * passage without a comment adds nothing.
     */
    fun userWords(quotes: List<QuotedPassage>, box: String, first: Int = 1, total: Int = quotes.size): String {
        val numbered = total > 1
        val comments = quotes.mapIndexedNotNull { i, q ->
            q.comment.trim().takeIf { it.isNotEmpty() }?.let { if (numbered) "[${first + i}] $it" else it }
        }
        return listOfNotNull(comments.joinToString("\n").ifEmpty { null }, box.trim().ifEmpty { null }).joinToString("\n\n")
    }

    /**
     * The message as Markdown, for a coding agent and for exports: each passage as a `>` block (a blank line in it
     * as `>`), its comment after it, a blank line between them (so the comment isn't read as part of the quote),
     * then the box's [box].
     */
    fun markdown(quotes: List<QuotedPassage>, box: String): String {
        val blocks = quotes.map { q ->
            val quoted = blockQuote(q.text)
            q.comment.trim().takeIf { it.isNotEmpty() }?.let { "$quoted\n\n$it" } ?: quoted
        }
        return (blocks + listOfNotNull(box.trim().ifEmpty { null })).joinToString("\n\n")
    }

    /** [text] with every line prefixed `> `, a blank one `>`. */
    fun blockQuote(text: String): String = text.lines().joinToString("\n") { if (it.isBlank()) ">" else "> $it" }
}
