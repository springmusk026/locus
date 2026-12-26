package dev.locus.core.markdown.code

/** Where a comment's mark counts as one. */
internal enum class Place {
    Anywhere,

    /** At the start of a word: `echo a#b # comment`. */
    WordStart,

    /** With only spaces before it on its line. */
    LineStart,

    /** With nothing before it on its line. */
    FirstColumn,
}

/** A comment from [open] to [close], or to the end of the line when that is null. [unless]: a character after [open] that makes it something else. */
internal class Comment(
    val open: String,
    val close: String? = null,
    val nested: Boolean = false,
    val place: Place = Place.Anywhere,
    val unless: Char? = null,
    val ignoreCase: Boolean = false,
)

/** How a string holds its own closing quote. */
internal enum class Escape(val mark: Char?) {
    None(null),
    Backslash('\\'),
    Backtick('`'),

    /** Written twice: `'it''s'`. */
    Doubled(null),

    /** SQL: written twice, or MySQL's `\'`, told from a string ending in a backslash (`'C:\'`) by the letter after it. */
    Sql(null),
}

/** Code inside a string: `${name}`. [grammar] is null for the string's own language. [literalTwice]: a doubled [open] is text (`{{`). */
internal class Hole(val open: String, val close: String, val grammar: (() -> Grammar)? = null, val literalTwice: Boolean = false)

/**
 * A kind of string. One that can't span [lines] ends with its line whatever it holds, so a stray quote
 * costs a line and never the rest of the file. [role] is null for quoted names, which stay plain.
 */
internal class Quote(
    val open: String,
    val close: String = open,
    val lines: Boolean = false,
    val escape: Escape = Escape.Backslash,
    val holes: List<Hole> = emptyList(),
    val role: CodeRole? = CodeRole.Text,
) {
    /** The characters inside that need a look; all others are skipped. */
    private val stops: String = buildString {
        append(close[0])
        escape.mark?.let { append(it) }
        if (escape == Escape.Sql) append('\\')
        holes.forEach { append(it.open[0]) }
    }

    fun stopsAt(c: Char): Boolean = stops.indexOf(c) >= 0
}

/**
 * A rule for what the tables can't say (a regex literal, a JSX element, a heredoc). At the scanner's position: does its
 * work, moves the scanner on and answers true, or leaves all as it was and answers false.
 */
internal fun interface Special {
    fun tries(scanner: CodeScanner, frame: CodeFrame): Boolean
}

/** [Special] for the word from the scanner's position until [end]. */
internal fun interface WordRule {
    fun tries(scanner: CodeScanner, frame: CodeFrame, end: Int): Boolean
}

/** A language as the scanner sees it. */
internal class Grammar(
    val keywords: Set<String> = emptySet(),
    val ignoreCase: Boolean = false,
    val comments: List<Comment> = emptyList(),
    /** Longest first: `"""` before `"`. */
    val quotes: List<Quote> = emptyList(),
    /** Strings that a word before the quote makes special: Python's `f"…"`. */
    val prefixed: Map<String, List<Quote>> = emptyMap(),
    /** Whether a quote at the scanner's position opens a string, for text that is mostly prose: YAML. Null for always. */
    val quoteStarts: ((CodeScanner, CodeFrame) -> Boolean)? = null,
    /** Tried in order before comments and quotes, at the characters in [specialAt]. */
    val specials: List<Special> = emptyList(),
    specialAt: String = "",
    val wordRule: WordRule? = null,
    /** Characters beside letters, digits and `_` that a word may start with or hold. */
    val wordStart: String = "",
    val wordPart: String = "",
    /** `@name` is an annotation, a decorator or the like. */
    val annotations: Boolean = true,
    /** A backslash outside strings takes the next character with it. */
    val escapes: Boolean = false,
    val numberPart: String = "",
    val punctuation: String = ",.:;",
    val marks: String = "()={}<>-+[]|&",
) {
    val longestKeyword: Int = keywords.maxOfOrNull { it.length } ?: 0

    private val opening = BooleanArray(ASCII).also { on ->
        (specialAt + comments.joinToString("") { it.open.take(1) } + quotes.joinToString("") { it.open.take(1) }).forEach { on[it.code] = true }
        if (ignoreCase) comments.forEach { on[it.open[0].uppercaseChar().code] = true; on[it.open[0].lowercaseChar().code] = true }
    }

    private val roles = arrayOfNulls<CodeRole>(ASCII).also { roles ->
        punctuation.forEach { roles[it.code] = CodeRole.Punctuation }
        marks.forEach { roles[it.code] = CodeRole.Mark }
    }

    /** Whether a comment, string or special may start with [c]. */
    fun opensWith(c: Char): Boolean = c.code < ASCII && opening[c.code]

    /** The colour of [c] standing alone, or null for none. */
    fun roleOf(c: Char): CodeRole? = if (c.code < ASCII) roles[c.code] else null

    fun startsWord(c: Char): Boolean = c.isLetter() || c == '_' || wordStart.indexOf(c) >= 0

    fun inWord(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || wordPart.indexOf(c) >= 0

    private companion object {
        const val ASCII = 128
    }
}

internal fun words(vararg lists: String): Set<String> = lists.flatMapTo(HashSet()) { it.split(' ') }
