package dev.locus.core.agent.home

import dev.locus.core.agent.home.MemoryTidy.Proposal

/** Applying one accepted tidy-up proposal ([MemoryTidy.apply]), called under the memory's lock ([MemoryStore.atomically]). */
internal object TidyApply {
    /** Applies [p] through [store], under its lock; the topic it was skipped for, or null when it was applied. */
    fun one(p: Proposal, store: MemoryStore): String? = when (p) {
        // A new note never replaces one: if a note of that name was saved meanwhile, it is skipped.
        is Proposal.New -> if (store.hasMemory(p.topic)) {
            p.topic
        } else {
            store.saveMemory(
                p.topic, p.summary, p.content,
                by = MemoryAuthor.IMPORT,
                chatId = p.chat.id,
                // Imported text is outside content (docs/design/taint.md): the note stays flagged, as one
                // saved by a run that read the chat with chat_history_read would be.
                taintedBy = listOf(MemorySuggest.TAINT_SOURCE),
            )
            null
        }
        else -> when {
            p.sources.any { e -> store.memoryTopic(e.topic.name)?.let { MemoryTidy.fingerprint(it.content, it.summary) } != e.fingerprint } -> p.sources.first().topic.name
            p is Proposal.Merge -> merge(p, store)
            p is Proposal.Delete -> null.also { store.forgetMemory(p.entry.topic.name) }
            else -> null
        }
    }

    /**
     * Saves merge [p] and forgets its sources; skipped ([p]'s topic) when a note of its new name was saved since the
     * tidy-up read the notes, which it would otherwise replace (#566).
     */
    private fun merge(p: Proposal.Merge, store: MemoryStore): String? {
        val target = store.memoryTopic(p.topic)?.name
        if (target != null && p.sources.none { it.topic.name == target }) return p.topic
        val origins = p.sources.mapNotNull { it.topic.provenance }
        val newest = p.sources.maxByOrNull { it.topic.provenance?.savedAt ?: it.topic.modified }
        store.saveMemory(
            p.topic, p.summary, p.content,
            by = MemoryAuthor.TIDY,
            chatId = newest?.topic?.provenance?.chatId ?: origins.firstNotNullOfOrNull { it.chatId },
            taintedBy = origins.flatMap { it.taintedBy }.toSortedSet(),
            mergedFrom = p.sources.map { it.topic.name },
        )
        p.sources.map { it.topic.name }.filter { it != p.topic }.forEach { store.forgetMemory(it) }
        return null
    }
}
