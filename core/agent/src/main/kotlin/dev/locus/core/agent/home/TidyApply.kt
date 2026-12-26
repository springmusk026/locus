package dev.locus.core.agent.home

import dev.locus.core.agent.home.MemoryTidy.Proposal

/**
 * Applying one accepted tidy-up proposal ([MemoryTidy.apply]), called under the memory's lock ([MemoryStore.atomically]).
 * A change is several files, and writing one may fail with the ones before it written: applied again, the proposal
 * recognizes its own half-made change and finishes it.
 */
internal object TidyApply {
    /** Applies [p] through [store], under its lock; the topic it was skipped for, or null when it was applied. */
    fun one(p: Proposal, store: MemoryStore): String? = when (p) {
        is Proposal.New -> add(p, store)
        is Proposal.Merge -> merge(p, store)
        is Proposal.Delete -> delete(p, store)
    }

    /** A new note never replaces one: if a note of that name was saved meanwhile, it is skipped. */
    private fun add(p: Proposal.New, store: MemoryStore): String? {
        val there = store.memoryTopic(p.topic)
        if (there?.savedFrom(p) == false) return p.topic
        store.saveMemory(
            p.topic, p.summary, p.content,
            by = MemoryAuthor.IMPORT,
            chatId = p.chat.id,
            // Imported text is outside content (docs/design/taint.md): the note stays flagged, as one
            // saved by a run that read the chat with chat_history_read would be.
            taintedBy = listOf(MemorySuggest.TAINT_SOURCE),
        )
        return null
    }

    private fun delete(p: Proposal.Delete, store: MemoryStore): String? {
        val name = p.entry.topic.name
        // Gone already: only what a forget that failed left of it (its index line) is taken away.
        val ours = !store.hasMemory(name) || !changed(p.entry, store)
        return if (ours && store.forgetMemory(name)) null else name
    }

    /**
     * Saves merge [p] and forgets its sources. Skipped when one of them changed since the tidy-up read it, or ([p]'s
     * topic) when a note of its new name was saved meanwhile, which it would otherwise replace (#566).
     */
    private fun merge(p: Proposal.Merge, store: MemoryStore): String? {
        val target = store.memoryTopic(p.topic)
        val begun = target != null && begun(p, target)
        val skip = when {
            begun -> null
            p.sources.any { changed(it, store) } -> p.sources.first().topic.name
            target != null && p.sources.none { it.topic.name == target.name } -> p.topic
            else -> null
        }
        if (skip != null) return skip
        if (target == null || !target.mergedFrom(p)) saveMerged(p, store)
        // Going on after a failure, a source edited meanwhile stays; one already gone may have left its index line.
        p.sources.filter { it.topic.name != p.topic && (!store.hasMemory(it.topic.name) || !changed(it, store)) }.forEach { store.forgetMemory(it.topic.name) }
        return null
    }

    private fun saveMerged(p: Proposal.Merge, store: MemoryStore) {
        val origins = p.sources.mapNotNull { it.topic.provenance }
        val newest = p.sources.maxByOrNull { it.topic.provenance?.savedAt ?: it.topic.modified }
        store.saveMemory(
            p.topic, p.summary, p.content,
            by = MemoryAuthor.TIDY,
            chatId = newest?.topic?.provenance?.chatId ?: origins.firstNotNullOfOrNull { it.chatId },
            taintedBy = origins.flatMap { it.taintedBy }.toSortedSet(),
            mergedFrom = p.sources.map { it.topic.name },
        )
    }

    /** Whether [target], the note at [p]'s topic, is what applying [p] wrote before it failed. */
    private fun begun(p: Proposal.Merge, target: AgentHome.MemoryTopic): Boolean {
        val source = p.sources.firstOrNull { it.topic.name == target.name }
        return when {
            !target.holds(p.content) -> false
            target.mergedFrom(p) -> target.provenance != source?.topic?.provenance
            // Over one of its sources: the new text, with that source's record still.
            source != null -> target.provenance == source.topic.provenance && target.fingerprint != source.fingerprint
            else -> target.unrecorded
        }
    }

    private fun changed(e: MemoryTidy.Entry, store: MemoryStore): Boolean = store.memoryTopic(e.topic.name)?.fingerprint != e.fingerprint

    private val AgentHome.MemoryTopic.fingerprint: String get() = MemoryTidy.fingerprint(content, summary)

    private fun AgentHome.MemoryTopic.holds(text: String): Boolean = content.trim() == text.trim()

    /** Where it came from isn't known: the record is written after the note. */
    private val AgentHome.MemoryTopic.unrecorded: Boolean get() = provenance.let { it == null || it.by == MemoryTrust.UNKNOWN_ORIGIN }

    /** This note is what applying [p] wrote, whole or before it failed. */
    private fun AgentHome.MemoryTopic.savedFrom(p: Proposal.New): Boolean =
        holds(p.content) && (unrecorded || (provenance?.by == MemoryAuthor.IMPORT && provenance.chatId == p.chat.id))

    private fun AgentHome.MemoryTopic.mergedFrom(p: Proposal.Merge): Boolean =
        provenance?.by == MemoryAuthor.TIDY && provenance.mergedFrom == p.sources.map { it.topic.name }
}
