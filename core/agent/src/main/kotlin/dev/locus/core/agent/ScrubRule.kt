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
 * A credential's name with what stands before its value ([names]), then the value itself, whose pattern [value] gives for a
 * number of characters: [least] or more.
 */
internal class NamedValue(names: String, least: Int, value: (times: String) -> String) {
    /** The name and the whole value. */
    val regex = Regex("(?i)" + names + value("{$least,}+"))

    /** The name, up to where a value starts. The value isn't part of the match, so a name inside it is found next. */
    val starts = Regex("(?i)$names(?=${value("{$least}")})")

    /** The value alone. */
    val value = Regex("(?i)" + value("{$least,}+"))
}

/** Where a pattern matched in a text, and its first group. */
internal class Near(val start: Int, val end: Int, val name: String)

/**
 * This pattern's match right at [at] in [text], read from a short piece around it: [BEFORE] chars for what its lookbehinds
 * need, and as many after it as it reads. On Android each new matcher, each `region()` and each `find(from)` copies its
 * whole input, so one on all of [text] per match would make long texts slow.
 */
internal fun Regex.matchNear(text: CharSequence, at: Int): Near? {
    val from = maxOf(0, at - BEFORE)
    var after = AFTER
    while (true) {
        val to = at + minOf(after, text.length - at)
        val piece = text.substring(from, to)
        val matcher = toPattern().matcher(piece).useAnchoringBounds(false).useTransparentBounds(true).region(at - from, piece.length)
        val matches = matcher.lookingAt()
        // Whether more text could have changed the answer.
        if (to == text.length || !matcher.hitEnd()) {
            return if (matches) Near(at, from + matcher.end(), if (matcher.groupCount() > 0) matcher.group(1).orEmpty() else "") else null
        }
        after *= 2
    }
}

/** More than any lookbehind of [SecretScrubber]'s patterns reads: 127 chars, from a value back over the `key=value;` before it. */
private const val BEFORE = 160
private const val AFTER = 256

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
 * of a value are searched for such a name, and one matcher goes over the text once ([matchNear] does the rest), so this
 * stays linear.
 */
internal class NamedValueRule(
    private val named: NamedValue,
    keep: Int,
    label: String,
    /** Whether the value of the match that starts at `start` is an ordinary word, which stays. */
    private val ordinary: (text: CharSequence, start: Int, value: Int) -> Boolean = { _, _, _ -> false },
    /** What a value may run into: a credential that starts in it and ends after it. */
    private val runsInto: List<Regex> = CREDENTIALS,
) : ScrubRule(named.regex, keep, label) {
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

    internal fun found(text: CharSequence): List<Found> {
        val found = mutableListOf<Found>()
        val starts = named.starts.toPattern().matcher(text)
        var from = 0
        while (starts.find()) {
            // A name in a value that is already taken.
            if (starts.start() < from) continue
            val value = starts.end()
            from = if (ordinary(text, starts.start(), value)) {
                value
            } else {
                val end = checkNotNull(named.value.matchNear(text, value)).end
                val under = inner(text, value, end, NAMED)?.takeIf { nested(text, starts.end(1), it) }
                under?.start ?: endOf(text, value, end).also { found += Found(starts.start(), starts.end(keep), it) }
            }
        }
        return found
    }

    /** Where the value that ends at [end] ends together with the credential it runs into, and with the one that runs into. */
    private fun endOf(text: CharSequence, value: Int, end: Int): Int {
        var to = end
        while (true) to = (inner(text, value, to, runsInto) ?: break).end
        // A private key block has its own pattern, which needs all of it.
        val key = to - BEGIN.length
        return if (key > value && text.startsWith(BEGIN, key) && KEY_BLOCK.matchNear(text, key) != null) key else to
    }

    /** The match of one of [patterns] that starts in the value from [value] to [end] and ends after it. */
    private fun inner(text: CharSequence, value: Int, end: Int, patterns: List<Regex>): Near? {
        val from = maxOf(value, end - REACH)
        // Most values hold no name at all, and a name is always whole inside the value.
        if (!NAME_WORD.containsMatchIn(text.substring(from, end))) return null
        return (from until end).asSequence()
            .filter { it == value || !text[it - 1].isLetterOrDigit() && text[it - 1] != '_' }
            .firstNotNullOfOrNull { i -> patterns.firstNotNullOfOrNull { p -> p.matchNear(text, i)?.takeIf { it.end > end } } }
    }

    /** Whether [inner] stands under the name that ends at [name]: on a later line or in brackets, with a name that can't be a value itself. */
    private fun nested(text: CharSequence, name: Int, inner: Near): Boolean {
        if (inner.start - name > MOST_BETWEEN) return false
        val between = text.substring(name, inner.start)
        return between.none { it.isLetterOrDigit() } && between.any { it in "\n\r{[(" } &&
            PLAIN_NAME.matches(inner.name) && LAST_WORD.containsMatchIn(inner.name)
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

        /**
         * With a credential whose value is already a label (`[secret]`, `[redacted: …]`), so scrubbing twice is the same as once;
         * after a scheme too (`authorization: Bearer [secret]`), whose rule runs first.
         */
        private val NAMED = CREDENTIALS + listOf(SecretScrubber.CREDENTIAL_NAME, SecretScrubber.AWS_NAME).map { name ->
            Regex("(?i)" + name + SecretScrubber.ASSIGN + """(?:(?:bearer|basic)\s{1,8}+)?\[(?:secret|redacted)""")
        }
    }
}
