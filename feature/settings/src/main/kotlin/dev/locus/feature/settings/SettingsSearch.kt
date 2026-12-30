package dev.locus.feature.settings

import java.text.Normalizer
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max

/**
 * One thing Settings' search finds, in the app's language: a page, a setting, or something of the user's own on one (a
 * provider, a machine). [path] is where it stands, [words] what people call it otherwise. Tapping it opens [page] at
 * [anchor] ([setting]), or at its top for none. With [explained] the result shows [about] too, where the name alone could
 * be taken for something else: "Telegram" is the user's own bot, "Telegram channel" Locus's news.
 */
internal data class SettingEntry(
    val title: String,
    val path: String,
    val page: SettingsPage,
    val anchor: String? = null,
    val about: String = "",
    val words: String = "",
    val explained: Boolean = false,
)

/**
 * Finds settings by what was typed (docs/design/settings-search.md). It runs over [entries] in memory: nothing goes to a
 * network and nothing about a search is stored.
 *
 * Every word has to fit an entry: its title first, then [SettingEntry.words], the path, the description. A word fits as a
 * whole, as the start of one, or from three letters on inside one. Only a word that fits nothing anywhere counts as mistyped
 * and may differ by a letter (two from eight letters). When no entry has every word, the ones with most of them are shown.
 */
internal class SettingsSearch(private val entries: List<SettingEntry>) {
    private class Field(text: String, val weight: Double) {
        val words = searchWords(text)
        /** Without spaces, for scripts that write none. */
        val run = words.joinToString("")
    }

    private val fields = entries.map { listOf(Field(it.title, TITLE), Field(it.words, WORDS), Field(it.path, PATH), Field(it.about, ABOUT)) }

    fun find(query: String): List<SettingEntry> {
        val asked = searchWords(query).distinct()
        if (asked.isEmpty()) return emptyList()
        val scores = asked.map { word ->
            val literal = fields.map { best(it) { field -> literalFit(word, field) } }
            if (literal.any { it > 0 }) literal else fields.map { best(it) { field -> mistypedFit(word, field) } }
        }
        // A word most entries have ("Locus", "the") says little about which one was meant.
        val rarity = scores.map { s -> ln(1.0 + entries.size.toDouble() / max(1, s.count { it > 0 })) }
        val found = entries.indices.map { i -> Triple(i, scores.count { it[i] > 0 }, scores.indices.sumOf { scores[it][i] * rarity[it] }) }.filter { it.second > 0 }
        val whole = found.filter { it.second == asked.size }
        val top = found.maxOfOrNull { it.third } ?: 0.0
        return (whole.ifEmpty { found.filter { it.third >= top * NEARLY } }).sortedByDescending { it.third }.take(MOST).map { entries[it.first] }
    }

    private fun best(fields: List<Field>, fit: (Field) -> Double) = fields.maxOf { it.weight * fit(it) }

    private companion object {
        const val TITLE = 1.0
        const val WORDS = 0.7
        const val PATH = 0.45
        const val ABOUT = 0.3

        /** With no entry that has every word, how close to the best one an entry has to come. */
        const val NEARLY = 0.6
        const val MOST = 40

        fun literalFit(word: String, field: Field): Double = when {
            isHan(word) -> if (word in field.run) WHOLE else 0.0
            word in field.words -> WHOLE
            field.words.any { it.startsWith(word) } -> START
            // "steps" for "Step limit": an ending or two on what the setting says.
            field.words.any { it.length >= STEM && word.length - it.length in 1..2 && word.startsWith(it) } -> ENDING
            word.length >= INSIDE && field.words.any { word in it } -> PART
            else -> 0.0
        }

        fun mistypedFit(word: String, field: Field): Double {
            val allowed = if (word.length >= TWO_SLIPS) 2 else 1
            return when {
                isHan(word) -> mistypedHan(word, field)
                word.length < ONE_SLIP -> 0.0
                else -> field.words.maxOfOrNull { mistypedWord(word, it, allowed) } ?: 0.0
            }
        }

        /** Without spaces between words a slip is one pair of characters that isn't there. */
        fun mistypedHan(word: String, field: Field): Double {
            val pairs = word.windowed(2)
            return if (pairs.size > 1 && pairs.count { it in field.run } >= pairs.size - 1) SLIPPED - SLIP else 0.0
        }

        /** A whole word is likelier meant than the start of a longer one: "proxi" is proxy, not providers. */
        fun mistypedWord(typed: String, word: String, allowed: Int): Double {
            val slips = slips(typed, word, allowed)
            return if (slips > allowed) 0.0 else SLIPPED - SLIP * slips + if (word.length - typed.length <= allowed) SLIP / 2 else 0.0
        }

        // How well a word fits: as it is, as a start, with an ending or two, as a part, and with a slip, less for each.
        const val WHOLE = 1.0
        const val START = 0.9
        const val ENDING = 0.8
        const val PART = 0.6
        const val SLIPPED = 0.6
        const val SLIP = 0.1

        const val INSIDE = 3
        const val STEM = 4
        const val ONE_SLIP = 4
        const val TWO_SLIPS = 8
    }
}

private val Marks = Regex("\\p{Mn}+")

/**
 * [text] as search compares it: words in lower case without accents. Arabic letters that people write either way become one,
 * its tatweel and article go, and Chinese stays in runs of characters, apart from Latin words it touches ("SSH主机").
 */
internal fun searchWords(text: String): List<String> {
    val plain = Marks.replace(Normalizer.normalize(text, Normalizer.Form.NFKD), "").replace(Tatweel, "").lowercase(Locale.ROOT)
    return Runs.findAll(Spellings.entries.fold(plain) { t, (from, to) -> t.replace(from, to) }).map { withoutArticle(it.value) }.toList()
}

/** Chinese characters, or letters and digits of any other script: "SSH主机" is two. Written so Java's and Android's regex both know it. */
private val Runs = Regex("\\p{script=Han}+|(?:(?!\\p{script=Han})[\\p{L}\\p{N}])+")
private val Spellings = mapOf("ß" to "ss", "ı" to "i", "ى" to "ي", "ة" to "ه")
private const val Tatweel = "\u0640"

private fun withoutArticle(word: String): String =
    ArabicArticles.firstOrNull { word.startsWith(it) && word.length >= it.length + SHORTEST }?.let(word::removePrefix) ?: word

private const val SHORTEST = 3
private val ArabicArticles = listOf("وال", "بال", "ال")

private fun isHan(word: String) = Character.isIdeographic(word.codePointAt(0))

/**
 * How many slips (a letter missing, added, changed, or swapped with its neighbour) turn [typed] into the start of [word];
 * more than [allowed] when that many don't do it.
 */
internal fun slips(typed: String, word: String, allowed: Int): Int {
    if (word.length < typed.length - allowed) return allowed + 1
    val start = word.take(typed.length + allowed)
    var twoAgo = IntArray(0)
    var last = IntArray(start.length + 1) { it }
    for (i in 1..typed.length) {
        val row = IntArray(start.length + 1)
        row[0] = i
        for (j in 1..start.length) {
            val same = typed[i - 1] == start[j - 1]
            row[j] = minOf(last[j] + 1, row[j - 1] + 1, last[j - 1] + if (same) 0 else 1)
            if (swapped(typed, i, start, j)) row[j] = minOf(row[j], twoAgo[j - 2] + 1)
        }
        twoAgo = last
        last = row
    }
    return last.min()
}

private fun swapped(a: String, i: Int, b: String, j: Int) = minOf(i, j) > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]
