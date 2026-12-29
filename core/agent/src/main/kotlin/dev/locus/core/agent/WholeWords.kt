package dev.locus.core.agent

/*
 * Whether a text on an approval says a value: the one check for it, so that every surface means the same by "said"
 * (docs/design/approvals-waiting.md, "Where an approval can be answered").
 */

/** Whether [text] says [value] as a word or words of its own. Line breaks and spaces count as one space. */
fun saysWhole(text: String, value: String): Boolean = wordIn(text.oneLine(), value.oneLine()) != null

/** Whether [value] stands in [text] as whole lines, spaces and all but at its ends: how a message, or a file's changed lines, are drawn. */
fun saysLines(text: String, value: String): Boolean = linesIn(text, value) != null

/**
 * Where [text] has [word] on its own: neither side carries it on, as in a longer name, number, path or address. "main" isn't
 * said by "domain" or "main-old", nor 5 by "500" or "5.5", nor "/work/app" by "/work/app/old". A full stop, question mark,
 * exclamation mark or colon at its end is the sentence's. [folded]: [text] as [word] is to be compared with it, letter for letter.
 */
internal fun wordIn(text: String, word: String, folded: String = text): IntRange? = placesOf(folded, word).firstOrNull { at ->
    endsAWord(text.getOrNull(at.first - 1)) && (endsAWord(text.getOrNull(at.last + 1)) || text[at.last + 1] in SENTENCE_ENDS && endsAWord(text.getOrNull(at.last + 2)))
}

internal fun linesIn(text: String, value: String): IntRange? = placesOf(text, value.trim()).firstOrNull { at ->
    text.substring(0, at.first).substringAfterLast('\n').isBlank() && text.substring(at.last + 1).substringBefore('\n').isBlank()
}

internal fun String.oneLine(): String = replace(SPACES, " ").trim()

private fun placesOf(text: String, word: String): Sequence<IntRange> =
    if (word.isEmpty()) emptySequence() else generateSequence(text.indexOf(word)) { text.indexOf(word, it + 1) }.takeWhile { it >= 0 }.map { it until it + word.length }

/** Whether [beside] a word leaves it whole; null is the text's start or end. Anything not known to is taken for a part of the word. */
private fun endsAWord(beside: Char?): Boolean = beside == null || beside.isWhitespace() || beside in WORD_ENDS

private val SPACES = Regex("\\s+")

/** [TAKEN] stands where a value was taken out of a text. */
internal const val TAKEN = "\u0000"

private const val WORD_ENDS = TAKEN + "\"'`()[]{}<>,;|·→—–“”‘’«»‹›„‚「」『』《》〈〉（）【】，、。；：！？،؛؟"
private const val SENTENCE_ENDS = ".:?!"
