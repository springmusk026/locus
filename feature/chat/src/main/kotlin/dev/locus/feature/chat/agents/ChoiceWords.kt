package dev.locus.feature.chat.agents

import dev.locus.feature.chat.voice.VoiceAnswers

/**
 * The words that pick a choice by its number, in the app's language and English ([plus]): each position's numbers and
 * ordinals ("two", "dos"; "second", "segunda", "第二"), words said around them ("the", "option", "la", "个"), and the
 * negators that make an answer a no ("not now"), which then never matches a choice by containing it.
 */
internal data class ChoiceWords(
    val numbers: List<Set<String>> = EN_NUMBERS.map(::setOf),
    val ordinals: List<Set<String>> = EN_ORDINALS.map(::setOf),
    val fillers: Set<String> = setOf("the", "option", "number", "choice", "answer", "please"),
    val negators: Set<String> = VoiceAnswers().negators,
) {
    /** These words and [other]'s, position by position. */
    operator fun plus(other: ChoiceWords) = ChoiceWords(
        merge(numbers, other.numbers),
        merge(ordinals, other.ordinals),
        fillers + other.fillers,
        negators + other.negators,
    )

    private fun merge(a: List<Set<String>>, b: List<Set<String>>) = List(maxOf(a.size, b.size)) { a.getOrElse(it) { emptySet() } + b.getOrElse(it) { emptySet() } }

    companion object {
        private val EN_NUMBERS = listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten")
        private val EN_ORDINALS = listOf("first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth")

        /** A `|` list of positions, each its words separated by spaces, as [choicePhrase] matches them. */
        fun positions(list: String): List<Set<String>> = list.split('|').map { p -> p.split(' ').map(::choicePhrase).filter { it.isNotEmpty() }.toSet() }

        /** A list of words separated by spaces, as [choicePhrase] matches them. */
        fun words(list: String): Set<String> = list.split(' ').map(::choicePhrase).filter { it.isNotEmpty() }.toSet()
    }
}

/**
 * "2", "two", "the second", "option 2", "la segunda", "第二个": which option, counted from 1; null when it isn't a
 * number. In a language written without spaces, words said around it come off its ends.
 */
internal fun ordinal(said: String, words: ChoiceWords = ChoiceWords()): Int? {
    val kept = choicePhrase(said).split(' ').filter { it.isNotEmpty() && it !in words.fillers }.map { trimFillers(it, words.fillers) }
    // "the second one", "la segunda"
    val first = words.numbers.firstOrNull().orEmpty()
    val word = (if (kept.size == 2 && kept.last() in first) kept.dropLast(1) else kept).singleOrNull() ?: return null
    return word.toIntOrNull() ?: position(word, words.ordinals) ?: position(word, words.numbers)
}

private fun position(word: String, positions: List<Set<String>>): Int? = positions.indexOfFirst { word in it }.takeIf { it >= 0 }?.plus(1)

/** [word] without unspaced [fillers] at its start or end ("第二个" → "第二", "选项二" → "二"). */
private fun trimFillers(word: String, fillers: Set<String>): String {
    if (!unspacedWord(word)) return word
    var w = word
    for (f in fillers.filter(::unspacedWord).sortedByDescending { it.length }) {
        if (w.length > f.length && w.startsWith(f)) w = w.removePrefix(f)
        if (w.length > f.length && w.endsWith(f)) w = w.removeSuffix(f)
    }
    return w
}
