package dev.locus.core.model

/**
 * What a `device_play_media` call asks for in one line: "Hey Jude The Beatles". The approval card, the chat step and the
 * music app all get this same text, so nothing is asked for that isn't shown: `query` counts only when the call names no
 * title, artist, album or genre.
 */
object MusicWords {
    private val FIELDS = listOf("title", "artist", "album", "genre")
    private const val MAX = 200

    /** The words of a call whose arguments [arg] reads; empty for "play anything". */
    fun of(arg: (String) -> String?): String =
        FIELDS.mapNotNull { clean(arg(it)) }.joinToString(" ").ifEmpty { clean(arg("query")).orEmpty() }

    /** [text] on one line and of a sane length, or null when nothing is left. */
    fun clean(text: String?): String? = text.orEmpty().replace(Regex("[\\s\\p{Cntrl}]+"), " ").trim().take(MAX).trim().ifEmpty { null }
}
