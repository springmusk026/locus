package dev.locus.core.agent

import dev.locus.core.model.SplitSecrets
import dev.locus.core.model.SplitSecrets.Found

/**
 * One of [SecretScrubber]'s patterns and what becomes of a match: what stands up to the end of group [keep] (0: none of
 * it) stays, and [label] replaces the rest.
 */
internal open class ScrubRule(val regex: Regex, protected val keep: Int, protected val label: String) {
    private val template = (1..keep).joinToString("") { "$$it" } + Regex.escapeReplacement(label)

    /** [text] with each match replaced. */
    open fun replace(text: String): String = regex.replace(text, template)

    /** [text] with each match replaced that characters a person can't see split; the others are left to [replace]. */
    open fun replaceSplit(text: String): String = SplitSecrets.pattern(text, regex, keep, label)
}

/**
 * A rule for the value after a scheme's or a credential's name, which may itself start with another credential's name:
 *
 * ```yaml
 * secret:
 *   password: …
 * ```
 *
 * Where a credential ([CREDENTIALS]) starts inside a value and ends after it, a nested one (on a line of its own, or in
 * brackets) keeps its name and loses its value, and any other goes with the value around it. Only the last [REACH] chars
 * of a value are searched for such a name, so this stays linear.
 */
internal class NamedValueRule(
    regex: Regex,
    keep: Int,
    label: String,
    /** Whether the value of the match that starts at `start` is an ordinary word, which stays. */
    private val ordinary: (text: String, start: Int, value: Int) -> Boolean = { _, _, _ -> false },
    /** What a value may run into: a credential that starts in it and ends after it. */
    private val runsInto: List<Regex> = CREDENTIALS,
) : ScrubRule(regex, keep, label) {
    override fun replace(text: String): String {
        val found = found(text)
        if (found.isEmpty()) return text
        val out = StringBuilder(text.length)
        var at = 0
        for (f in found) {
            out.append(text, at, f.keep).append(label)
            at = f.end
        }
        return out.append(text, at, text.length).toString()
    }

    override fun replaceSplit(text: String): String = SplitSecrets.pattern(text, label, ::found)

    private fun found(text: String): List<Found> {
        val found = mutableListOf<Found>()
        var from = 0
        while (from < text.length) {
            val match = regex.find(text, from) ?: break
            val end = match.range.last + 1
            val kept = match.groups[keep]!!.range.last + 1
            val value = (kept until end).first { !text[it].isWhitespace() }
            val under = inner(text, value, end, NAMED)?.takeIf { nested(text, match.groups[1]!!.range.last + 1, it) }
            from = when {
                ordinary(text, match.range.first, value) -> value
                under != null -> under.range.first
                else -> endOf(text, value, end).also { found += Found(match.range.first, kept, it) }
            }
        }
        return found
    }

    /** Where the value that ends at [end] ends together with the credential it runs into, and with the one that runs into. */
    private fun endOf(text: String, value: Int, end: Int): Int {
        var to = end
        while (true) to = (inner(text, value, to, runsInto) ?: break).range.last + 1
        // A private key block has its own pattern, which needs all of it.
        val key = to - BEGIN.length
        return if (key > value && KEY_BLOCK.matchesAt(text, key)) key else to
    }

    /** The match of one of [patterns] that starts in the value from [value] to [end] and ends after it. */
    private fun inner(text: String, value: Int, end: Int, patterns: List<Regex>): MatchResult? {
        val from = maxOf(value, end - REACH)
        // Most values hold no name at all, and a name is always whole inside the value.
        if (!NAME_WORD.containsMatchIn(text.substring(from, end))) return null
        return (from until end).asSequence()
            .filter { it == value || !text[it - 1].isLetterOrDigit() && text[it - 1] != '_' }
            .firstNotNullOfOrNull { i -> patterns.firstNotNullOfOrNull { p -> p.matchAt(text, i)?.takeIf { it.range.last >= end } } }
    }

    /** Whether [inner] stands under the name that ends at [name]: on a later line or in brackets, with a name that can't be a value itself. */
    private fun nested(text: String, name: Int, inner: MatchResult): Boolean {
        val between = text.substring(name, inner.range.first)
        return between.length <= MOST_BETWEEN && between.none { it.isLetterOrDigit() } && between.any { it in "\n\r{[(" } &&
            PLAIN_NAME.matches(inner.groupValues[1]) && LAST_WORD.containsMatchIn(inner.groupValues[1])
    }

    companion object {
        /** A name (76 chars at most), its quote, spaces and `=` or `:` fit in this. */
        private const val REACH = 128
        private const val MOST_BETWEEN = 32
        private const val BEGIN = "-----BEGIN"

        /** A name of ordinary words, in one of the usual styles: `db_password`, `DB_PASSWORD`, `X-Api-Key`, `clientSecret`. */
        private val PLAIN_NAME = Regex("""[a-z]{1,20}+(?:[_.\-][a-z]{1,20}+)*+|[A-Z]{1,20}+(?:[_.\-][A-Z]{1,20}+)*+|(?:[a-z]{1,20}+|[A-Z][a-z]{0,20}+)(?:[_\-]?[A-Z][a-z]{1,20}+)*+""")

        /** What a credential's name ends with, a word of its own there: not `xkqtoken`. */
        private val LAST_WORD = Regex("""(?:^|[_.\-]|(?<=[a-z])(?=[A-Z]))(?i:(?:api|secret|private|access)?key|authorization|passw(?:or)?d|secret|token|id)$""")
        private val KEY_BLOCK = Regex(SecretScrubber.PEM_BEGIN)

        /** Every name of [CREDENTIALS] holds one of these. */
        private val NAME_WORD = Regex("(?i)key|authorization|passw|secret|token|bearer|basic")
        val CREDENTIALS = listOf(SecretScrubber.CREDENTIAL, SecretScrubber.AWS_LABELLED, SecretScrubber.AWS_SECRET_KEY)

        /** With a credential whose value is already a label (`[secret]`, `[redacted: …]`), so scrubbing twice is the same as once. */
        private val NAMED = CREDENTIALS + listOf(SecretScrubber.CREDENTIAL_NAME, SecretScrubber.AWS_NAME).map { name ->
            Regex("(?i)" + name + SecretScrubber.ASSIGN + """\[(?:secret|redacted)""")
        }
    }
}
