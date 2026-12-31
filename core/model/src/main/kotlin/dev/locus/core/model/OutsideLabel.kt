package dev.locus.core.model

/**
 * A short name from outside Locus (a web page's button, a restored connector), fit to be quoted in Locus's own text: one
 * line, no hidden, control or direction characters, no quote marks (it stands between Locus's), and at most [max]
 * characters, a longer one ending in "…". Blank when nothing is left.
 */
fun outsideLabel(text: String, max: Int): String {
    val plain = buildString {
        HiddenText.strip(text).codePoints().forEach { cp ->
            when {
                Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp) -> append(' ')
                cp in QUOTES -> append('\'')
                Character.getType(cp) != Character.FORMAT.toInt() || cp == ZWNJ || cp == ZWJ -> appendCodePoint(cp)
            }
        }
    }.replace(SPACES, " ").trim()
    if (plain.length <= max) return plain
    val cut = if (Character.isHighSurrogate(plain[max - 2])) max - 2 else max - 1
    return plain.take(cut).trimEnd() + "…"
}

private val SPACES = Regex(" +")

/** Every mark a language's own quotes use, straight ones included. */
private val QUOTES = "\"“”„‟«»‹›「」『』〝〞〟＂❝❞".map { it.code }.toSet()
private const val ZWNJ = 0x200C
private const val ZWJ = 0x200D
