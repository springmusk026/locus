package dev.locus.core.markdown

/**
 * Results worked out from a saved text (parsed Markdown, prepared maths, highlighted code), kept outside
 * composition. A `remember` is lost when a row scrolls out of a lazy list, so without this a reply was
 * parsed again on the main thread each time it scrolled back in.
 *
 * Least recently used first out, bounded by the total length of the texts kept ([maxChars]): what a
 * result costs in memory grows with its text. A text longer than that is worked out every time and not
 * kept, so one huge document can't push every reply out. Text that changes on every frame (a stream)
 * belongs elsewhere; it would only cycle through here. Safe to use from any thread; [compute] may run
 * twice for one key when two threads ask at once.
 */
class TextCache<K : Any, V : Any>(
    private val maxChars: Int,
    private val chars: (K) -> Int,
    private val compute: (K) -> V,
) {
    private val entries = LinkedHashMap<K, V>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var size = 0

    /** How many times [compute] ran: for tests. */
    @Volatile var computed: Int = 0
        private set

    /** The total length of the texts kept, at most maxChars. */
    val keptChars: Int get() = synchronized(this) { size }

    operator fun get(key: K): V = synchronized(this) { entries[key] } ?: compute(key).also { value ->
        synchronized(this) {
            computed++
            keep(key, value)
        }
    }

    /** Keeps [value], first out the least recently used until the texts fit; a text too long for the bound isn't kept. */
    private fun keep(key: K, value: V) {
        val cost = chars(key).coerceAtLeast(1)
        if (cost > maxChars) return
        if (entries.put(key, value) == null) size += cost
        val oldest = entries.entries.iterator()
        while (size > maxChars && oldest.hasNext()) {
            size -= chars(oldest.next().key).coerceAtLeast(1)
            oldest.remove()
        }
    }

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
    }
}
