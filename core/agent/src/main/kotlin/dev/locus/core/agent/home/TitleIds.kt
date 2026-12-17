package dev.locus.core.agent.home

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/**
 * A file-safe id from a title the user or a skill author wrote, in any script: lowercase latin letters,
 * digits and single hyphens ([AgentHome.SKILL_NAME]), at most [from]'s `maxLength`.
 *
 * Latin titles give their slug, with accents folded ("Café notes" → "cafe-notes", "Straße" → "strasse"). Letters
 * or digits of another script can't go into the id, so a short tag of the whole title is added instead
 * ("天气预报" → "skill-3f9a1c0b", "Thai สรุปข่าว" → "thai-8d2e…"). The tag is a hash, so the same title
 * always gives the same id (a newer copy of an imported skill finds the one already saved) and different
 * titles don't collide. They all used to become one id ("note"), so a second one replaced the first.
 */
object TitleIds {
    private val NOT_ID = Regex("[^a-z0-9]+")
    private val MARKS = Regex("\\p{M}+")
    private val WORD = Regex("[\\p{L}\\p{N}]")
    private const val TAG_HEX = 8

    fun from(title: String, fallback: String, maxLength: Int = MAX_LENGTH): String {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return fallback
        val folded = latinLetters(MARKS.replace(Normalizer.normalize(trimmed, Normalizer.Form.NFKD), "").lowercase(Locale.ROOT))
        val latin = NOT_ID.replace(folded, "-").trim('-')
        // Letters or digits the id couldn't keep: anything of another script left after folding.
        val dropped = WORD.containsMatchIn(NOT_ID_KEEP.replace(folded, ""))
        val room = maxLength - TAG_HEX - 1
        return if (!dropped && latin.isNotEmpty()) {
            latin.take(maxLength).trim('-')
        } else {
            "${latin.ifEmpty { fallback }.take(room).trim('-').ifEmpty { fallback.take(room) }}-${tag(trimmed)}"
        }
    }

    /** Latin letters that don't fold to a-z by dropping a mark: written out as they usually are in ASCII. */
    private val LATIN = mapOf(
        'ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'ø' to "o", 'ł' to "l", 'đ' to "d", 'ð' to "d", 'þ' to "th", 'ı' to "i", 'ħ' to "h",
    )

    private fun latinLetters(text: String): String =
        if (text.none { it in LATIN }) text else buildString { text.forEach { c -> append(LATIN[c] ?: c) } }

    /** Everything that can't be in an id, apart from the letters and digits of other scripts. */
    private val NOT_ID_KEEP = Regex("[a-z0-9\\s\\p{P}\\p{S}\\p{Z}\\p{C}]+")

    private fun tag(title: String): String {
        val key = Normalizer.normalize(title, Normalizer.Form.NFC).lowercase(Locale.ROOT)
        val digest = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(TAG_HEX)
    }

    const val MAX_LENGTH = 64
}
