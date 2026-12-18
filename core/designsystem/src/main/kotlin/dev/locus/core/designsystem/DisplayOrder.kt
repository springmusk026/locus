package dev.locus.core.designsystem

import java.text.Collator
import java.util.Locale

/**
 * Orders what a person reads by [name], the way [locale] orders words ([Collator]): "Árbol.md" before
 * "zeta.md", and case only breaks ties. For lists on screen; an order the model reads or that is stored
 * keeps its own. Make one per sort: a [Collator] isn't safe to share between threads.
 */
fun <T> displayOrder(locale: Locale = Locale.getDefault(), name: (T) -> String): Comparator<T> {
    val collator = Collator.getInstance(locale)
    return Comparator { a, b -> collator.compare(name(a), name(b)) }
}

/** This list sorted by [name] in [locale]'s order ([displayOrder]). */
fun <T> Iterable<T>.sortedForDisplay(locale: Locale = Locale.getDefault(), name: (T) -> String): List<T> =
    sortedWith(displayOrder(locale, name))
