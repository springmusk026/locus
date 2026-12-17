package dev.locus.core.data.search

import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.model.Role

/**
 * A search result's snippet from an agent chat's transcript (docs/design/unified-agent-chats.md, "Search"): the
 * newest message, the user's or the agent's, with the most of the search's terms, cut to a few words around its
 * first match, as Locus's own chats get from their full-text index. Tool calls and thoughts aren't searched.
 */
object TranscriptSnippet {
    /** Words of context before the first match. */
    private const val BEFORE = 6

    /** The match found in [items] for [query], or null when no message has any of its terms. [updatedAt]: the chat's last activity, for a reply's time. */
    fun find(items: List<ExternalItem>, query: SearchQuery, updatedAt: Long, words: Int = ChatSearch.SNIPPET_TOKENS): MessageMatch? {
        // No terms (a query of single letters searches titles only): nothing matches.
        val (item, text, hits) = items.asReversed().asSequence()
            .mapNotNull { item -> textOf(item)?.let { item to it } }
            .map { (item, text) -> Triple(item, text, matchedWords(text, query)) }
            .filter { it.third.isNotEmpty() }
            .maxByOrNull { (_, text, _) -> query.terms.count { term -> matched(text, listOf(term)).isNotEmpty() } }
            ?: return null
        return MessageMatch(
            id = item.key,
            role = if (item is ExternalItem.User) Role.USER else Role.ASSISTANT,
            createdAt = (item as? ExternalItem.User)?.at?.takeIf { it > 0 } ?: updatedAt,
            snippet = SearchSnippet.parse(window(text, hits, words)),
            onShownBranch = true,
        )
    }

    private fun textOf(item: ExternalItem): String? = when (item) {
        is ExternalItem.User -> item.text
        is ExternalItem.Agent -> item.text
        else -> null
    }.takeIf { !it.isNullOrBlank() }

    /** A word of [text]: where it starts and ends. */
    private data class Span(val start: Int, val end: Int)

    /** [text]'s words as [SearchQuery.words] splits them, with their places. */
    private fun spans(text: String): List<Span> {
        val out = mutableListOf<Span>()
        var start = -1
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val word = SearchQuery.words(String(Character.toChars(cp))).isNotEmpty()
            if (word && start < 0) start = i
            if (!word && start >= 0) {
                out += Span(start, i)
                start = -1
            }
            i += Character.charCount(cp)
        }
        if (start >= 0) out += Span(start, text.length)
        return out
    }

    /** The indexes of [text]'s words that match a term of [query] (a phrase's words only where they come in order). */
    private fun matchedWords(text: String, query: SearchQuery): Set<Int> = matched(text, query.terms)

    private fun matched(text: String, terms: List<SearchQuery.Term>): Set<Int> {
        val words = spans(text).map { SearchQuery.fold(text.substring(it.start, it.end)) }
        val out = sortedSetOf<Int>()
        for (term in terms) {
            val wanted = term.words.map(SearchQuery::fold)
            for (start in 0..words.size - wanted.size) {
                val hit = wanted.indices.all { i ->
                    val w = words[start + i]
                    if (term.prefix && i == wanted.lastIndex) w.startsWith(wanted[i]) else w == wanted[i]
                }
                if (hit) out += start until start + wanted.size
            }
        }
        return out
    }

    /** [words] words of [text] from a little before its first match, matches marked as the index marks them. */
    private fun window(text: String, hits: Set<Int>, words: Int): String {
        val spans = spans(text)
        val from = (hits.first() - BEFORE).coerceAtLeast(0)
        val to = (from + words).coerceAtMost(spans.size) - 1
        return buildString {
            if (from > 0) append("… ")
            var at = spans[from].start
            for (i in from..to) {
                val span = spans[i]
                append(text, at, span.start)
                if (i in hits) append(SearchText.MATCH_START).append(text, span.start, span.end).append(SearchText.MATCH_END) else append(text, span.start, span.end)
                at = span.end
            }
            if (to < spans.lastIndex) append(" …") else append(text, at, text.length)
        }
    }
}
