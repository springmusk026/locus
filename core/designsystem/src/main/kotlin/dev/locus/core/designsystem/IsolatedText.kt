package dev.locus.core.designsystem

import android.content.res.Resources
import android.view.View
import java.util.Locale

/**
 * [text] (a path, line counts, an address) as it goes into one of Locus's sentences: in a right-to-left language it is
 * isolated, so "+12" keeps its sign and "/src" its slash on the left. Unchanged in every other language.
 */
fun Resources.leftToRight(text: String): String = isolated(text, LRI)

/** [text] someone else wrote, as it goes into one of Locus's sentences: isolated the same way, reading by its own first letter. */
fun Resources.isolated(text: String): String = isolated(text, FSI)

/**
 * [text] with each invisible character that changes the direction of what is around it written out (`[U+202E]`), in every
 * language: for a value the user decides on, so it reads in the order it has.
 */
fun directionShown(text: String): String =
    if (text.none { it in DIRECTIONS }) text else text.map { if (it in DIRECTIONS) "[U+%04X]".format(Locale.ROOT, it.code) else it.toString() }.joinToString("")

/** ALM, LRM and RLM, the embeddings and overrides, and the isolates. */
private const val DIRECTIONS = "\u061C\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069"

// Line by line: an isolate ends with its line.
private fun Resources.isolated(text: String, start: Char): String =
    if (configuration.layoutDirection != View.LAYOUT_DIRECTION_RTL) text else text.split('\n').joinToString("\n") { if (it.isEmpty()) it else "$start$it$PDI" }

private const val LRI = '\u2066'
private const val FSI = '\u2068'
private const val PDI = '\u2069'
