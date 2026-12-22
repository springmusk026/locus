package dev.locus.feature.chat

import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.repository.QuoteDrafts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf

/**
 * Every chat's unsent draft as the lists read it: [drafts]' text by chat, and "" for a chat that holds only quotes
 * ([quotes], docs/design/quote-reply.md). A chat in it has a draft: home lists it though it's empty, the chat list
 * says "Draft: Quote", and "Move draft to…" says the moved draft goes after it.
 */
internal fun draftTexts(drafts: ChatDrafts?, quotes: QuoteDrafts?): Flow<Map<String, String>> = when {
    quotes == null -> drafts?.drafts ?: flowOf(emptyMap())
    else -> combine(drafts?.drafts ?: flowOf(emptyMap()), quotes.quotes) { texts, waiting -> waiting.keys.associateWith { "" } + texts }
}
