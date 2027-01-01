package dev.locus.feature.chat

/**
 * A reply as it is read aloud: cleaned of credentials whole ([SpeechSecrets]) and only then cut into sentences, each in
 * its paragraph, so the reader can stop at one and go on from it. A place in it is a sentence's index.
 */
internal class SpokenText private constructor(private val sentences: List<Sentence>) {

    /** [text] keeps the space after it, so sentences put together again are the paragraph as it was. */
    private class Sentence(val text: String, val paragraph: Int)

    val isEmpty: Boolean get() = sentences.isEmpty()

    val paragraphs: Int get() = sentences.lastOrNull()?.let { it.paragraph + 1 } ?: 0

    /** The paragraph [sentence] is in, from 0. */
    fun paragraphOf(sentence: Int): Int = sentences.getOrNull(sentence)?.paragraph ?: 0

    /** Enough of the text to tell its language. */
    fun sample(max: Int): String = sentences.asSequence().map { it.text }.runningReduce { all, next -> "$all $next" }.firstOrNull { it.length >= max }?.take(max)
        ?: sentences.joinToString(" ") { it.text }

    /** Where "back" goes from [sentence]: its paragraph's start, or from there the one before; null at the very start. */
    fun back(sentence: Int): Int? {
        val start = startOf(paragraphOf(sentence))
        return if (start in 0 until sentence) start else (start - 1).takeIf { start > 0 }?.let { startOf(paragraphOf(it)) }
    }

    /** The start of the paragraph after [sentence]'s; null in the last. */
    fun forward(sentence: Int): Int? = startOf(paragraphOf(sentence) + 1).takeIf { it >= 0 }

    /**
     * The sentence [words] begin in, in the paragraph nearest to paragraph [near] that has them; the start of [near] itself
     * when none close by does. Only letters and digits count: the reader says no syntax, and ends lines with a stop.
     */
    fun find(words: String, near: Int): Int {
        val wanted = letters(words).take(WORDS)
        val at = near.coerceIn(0, (paragraphs - 1).coerceAtLeast(0))
        val found = if (wanted.isEmpty()) null else (0..REACH).flatMap { listOf(at + it, at - it) }.firstNotNullOfOrNull { sentenceWith(wanted, it) }
        return found ?: startOf(at).coerceAtLeast(0)
    }

    private fun sentenceWith(wanted: String, paragraph: Int): Int? {
        val inIt = sentences.withIndex().filter { it.value.paragraph == paragraph }.map { it.index to letters(it.value.text) }
        val offset = inIt.joinToString("") { it.second }.indexOf(wanted)
        var end = 0
        return if (offset < 0) null else inIt.firstOrNull { end += it.second.length; offset < end }?.first
    }

    private fun startOf(paragraph: Int): Int = sentences.indexOfFirst { it.paragraph == paragraph }

    /**
     * The text from sentence [from] on in pieces of at most [max] characters, whole sentences where they fit. With
     * [joined] a piece may hold several paragraphs, as short list items; else each paragraph starts one.
     */
    fun pieces(from: Int, max: Int, joined: Boolean): List<SpokenPiece> {
        val out = mutableListOf<SpokenPiece>()
        val held = StringBuilder()
        var first = from
        fun put(next: Int) {
            if (held.isNotBlank()) out += SpokenPiece(held.trim().toString(), first, next - 1)
            held.clear()
            first = next
        }
        for (i in from until sentences.size) {
            val text = sentences[i].text
            if (i > from && paragraphOf(i) != paragraphOf(i - 1)) if (joined) held.append(' ') else put(i)
            if (held.length + text.trimEnd().length > max) put(i)
            if (text.trimEnd().length > max) {
                SpeechText.chunks(text, max).mapTo(out) { SpokenPiece(it, i, i) }
                first = i + 1
            } else {
                held.append(text)
            }
        }
        put(sentences.size)
        return out
    }

    /** The sentence at character [offset] of a [piece] of one paragraph. */
    fun sentenceAt(piece: SpokenPiece, offset: Int): Int {
        var end = 0
        return (piece.first..piece.last).firstOrNull { end += sentences[it].text.length; offset < end } ?: piece.last
    }

    companion object {
        /** [text] as [SpeechText.prepare] made it, credentials said as [secret]. */
        fun of(text: String, secret: String): SpokenText = SpokenText(
            SpeechSecrets.clean(text, secret).split(LINES).map { it.trim() }.filter { it.isNotEmpty() }
                .flatMapIndexed { paragraph, line -> SpeechText.sentences(line).map { Sentence(it, paragraph) } },
        )

        private val LINES = Regex("\\n+")

        /** How much of a selection is looked for, and how many paragraphs away: a paragraph written over several lines is several here. */
        private const val WORDS = 40
        private const val REACH = 20

        private fun letters(text: String): String = text.filter { it.isLetterOrDigit() }.lowercase()
    }
}

/** What a voice says in one go: sentences [first] to [last] of a [SpokenText]. */
internal class SpokenPiece(val text: String, val first: Int, val last: Int)
