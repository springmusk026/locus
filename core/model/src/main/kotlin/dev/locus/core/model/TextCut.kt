package dev.locus.core.model

/** At most the first [max] characters, never ending in half a surrogate pair (an emoji cut in two shows as a broken glyph). */
fun String.takeWhole(max: Int): String {
    val cut = take(max)
    return if (cut.length < length && cut.isNotEmpty() && cut.last().isHighSurrogate()) cut.dropLast(1) else cut
}
