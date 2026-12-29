package dev.locus.core.browser

import dev.locus.core.model.HiddenText

/**
 * What a web page calls one of its buttons or fields, fit to be quoted on an approval. The page wrote it, so it must
 * not read as Locus's own words: one line, no hidden, control or direction characters, no quote marks (it stands
 * between Locus's), and at most [max] characters, a longer one ending in "…". Blank when nothing is left.
 */
internal fun pageLabel(text: String, max: Int = PAGE_LABEL_CHARS): String {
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

internal const val PAGE_LABEL_CHARS = 60

/** A page dialog's message, which is the question being answered, gets more room. */
internal const val PAGE_MESSAGE_CHARS = 1_000

private val SPACES = Regex(" +")

/** Every mark a language's own quotes use, straight ones included. */
private val QUOTES = "\"“”„‟«»‹›「」『』〝〞〟＂❝❞".map { it.code }.toSet()
private const val ZWNJ = 0x200C
private const val ZWJ = 0x200D
