package dev.locus.core.data.repository

import java.util.PriorityQueue

/**
 * The [limit] newest of [items] by [modified], newest first; ties keep the order they came in. [modified] is
 * asked once per item and only [limit] are kept at a time, so a large folder costs one stat per file instead of
 * a sort that asks each file again for every comparison.
 */
internal fun <T> newest(items: Sequence<T>, limit: Int, modified: (T) -> Long): List<T> {
    if (limit <= 0) return emptyList()
    // The oldest kept on top, so a newer item replaces it; among equal times the later one goes first.
    val kept = PriorityQueue<Triple<Long, Int, T>>(limit + 1, compareBy<Triple<Long, Int, T>> { it.first }.thenByDescending { it.second })
    items.forEachIndexed { i, item ->
        kept.add(Triple(modified(item), i, item))
        if (kept.size > limit) kept.poll()
    }
    return kept.sortedWith(compareByDescending<Triple<Long, Int, T>> { it.first }.thenBy { it.second }).map { it.third }
}
