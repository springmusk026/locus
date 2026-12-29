package dev.locus.core.model

import java.util.Locale

/**
 * The characters of a text that show as nothing, or move what is around them: the hidden ones ([HiddenText]), control
 * characters and Unicode's own line and paragraph ends. Where a person decides on a text (an approval), they are written
 * out as `[U+200B]`, or the text isn't enough to decide on. Plain line ends and tabs are none of them.
 */
object UnseenText {
    /** Whether [text] has any. */
    fun isIn(text: String): Boolean = text.indices.any { controls(text, it) } || HiddenText.places(text).isNotEmpty()

    /** [text] with each of them written out. */
    fun written(text: String): String {
        val places = (HiddenText.places(text) + text.indices.filter { controls(text, it) }).distinct().sorted()
        if (places.isEmpty()) return text
        val out = StringBuilder()
        var from = 0
        for (at in places) {
            val cp = text.codePointAt(at)
            out.append(text, from, at).append(String.format(Locale.ROOT, "[U+%04X]", cp))
            from = at + Character.charCount(cp)
        }
        return out.append(text, from, text.length).toString()
    }

    private fun controls(text: String, at: Int): Boolean = when (val c = text[at]) {
        '\n', '\t' -> false
        // Half of a Windows line end; on its own it is an old terminal's way back to the start of the line.
        '\r' -> text.getOrNull(at + 1) != '\n'
        LINE_END, PARAGRAPH_END -> true
        else -> c.isISOControl()
    }

    private const val LINE_END = '\u2028'
    private const val PARAGRAPH_END = '\u2029'
}
