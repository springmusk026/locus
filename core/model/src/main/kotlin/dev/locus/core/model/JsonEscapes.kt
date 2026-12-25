package dev.locus.core.model

/**
 * A text, or a copy of it with its JSON escapes read (`\"`, `\\`, `\n`, `\u0041`…), which knows where each of its chars is in
 * the original: [at] has where each starts, and one more entry for the end; null for the original itself. [SplitSecrets]
 * looks for a value in these copies too, since raw JSON (a tool's output, a log line, a file) writes it escaped, and
 * JSON kept in a JSON string escapes it once more.
 */
internal class JsonEscapes private constructor(val text: String, private val at: IntArray?) {
    constructor(text: String) : this(text, null)

    /** Where the char at [i] starts in the original. */
    fun start(i: Int): Int = at?.get(i) ?: i

    /** Where the char at [i] ends in the original. */
    fun end(i: Int): Int = at?.get(i + 1) ?: (i + 1)

    /** This text with one level of escapes read, or null when it has none. */
    fun read(): JsonEscapes? {
        var slash = text.indexOf('\\')
        if (slash < 0) return null
        val out = StringBuilder(text.length)
        val from = IntArray(text.length + 1)
        var i = 0
        while (i < text.length) {
            val plain = if (slash < 0) text.length else slash
            for (k in i until plain) from[out.length + k - i] = start(k)
            out.append(text, i, plain)
            i = plain
            if (i < text.length) {
                val n = length(i)
                from[out.length] = start(i)
                out.append(if (n == 1) '\\' else character(i))
                i += n
                slash = text.indexOf('\\', i)
            }
        }
        from[out.length] = start(text.length)
        return if (out.length == text.length) null else JsonEscapes(out.toString(), from)
    }

    /** The length of the escape at [i], 1 when the backslash there starts none. */
    private fun length(i: Int): Int {
        val next = text.getOrElse(i + 1) { ' ' }
        return when {
            next in LETTERS -> SHORT
            next == 'u' && i + UNICODE <= text.length && (i + SHORT until i + UNICODE).all { Character.digit(text[it], HEX) >= 0 } -> UNICODE
            else -> 1
        }
    }

    private fun character(i: Int): Char =
        if (text[i + 1] == 'u') text.substring(i + SHORT, i + UNICODE).toInt(HEX).toChar() else CHARACTERS[LETTERS.indexOf(text[i + 1])]

    private companion object {
        /** The short escapes: what follows the backslash, and in [CHARACTERS] the character each stands for. */
        const val LETTERS = "\"\\/bfnrt"
        const val CHARACTERS = "\"\\/\b\u000C\n\r\t"
        const val SHORT = 2

        /** The length of `\u0041`. */
        const val UNICODE = 6
        const val HEX = 16
    }
}
