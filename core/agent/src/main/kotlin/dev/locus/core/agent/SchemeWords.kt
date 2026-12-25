package dev.locus.core.agent

import dev.locus.core.model.SplitSecrets

/**
 * Tells the ordinary words after "basic" and "bearer" (`a basic understanding`, `bearer certificates`) from a credential
 * after the scheme's name (#964). Any doubt makes it a credential.
 *
 * - **Basic** is followed by the base64 of `user:password` (RFC 7617, section 2), so words of plain letters after it are
 *   prose, unless they decode to that.
 * - **Bearer** is followed by any text (RFC 6750, section 2.1), which could be a word too, so only the words that are
 *   written after it in prose are ([AFTER_BEARER]).
 *
 * Neither counts where a header or a credential's name stands right before the scheme (`Authorization: Bearer …`), where
 * something other than the end of a word follows ([ENDS]), or where it names a secret itself (`mysecretvalue`).
 */
internal object SchemeWords {
    /** Whether what starts at [value] in [text], after the scheme's name at [scheme], is prose. Read as a person sees it, without invisible characters. */
    fun ordinary(text: CharSequence, scheme: Int, value: Int): Boolean {
        val rest = SplitSecrets.visible(text.substring(value, minOf(text.length, value + LONGEST * 2)))
        val run = RUN.matchAt(rest, 0)?.value.orEmpty()
        val words = run.trimEnd('.', '-', '_')
        val known = when (text[scheme + 1]) {
            'e', 'E' -> words.lowercase() in AFTER_BEARER
            // "BASIC INSTRUCTIONS": capitals only after capitals.
            'A' -> words(words.lowercase()) && words.none { it.isLowerCase() } || words(words)
            else -> words(words)
        }
        return known && run.length <= LONGEST && ENDS.matchesAt(rest, run.length) &&
            !AFTER_NAME.containsMatchIn(SplitSecrets.visible(text.substring(maxOf(0, scheme - NAME_REACH), scheme)))
    }

    private fun words(run: String): Boolean =
        WORDS.matches(run) && run.split('-', '/').none { NAMES_SECRET.containsMatchIn(it) && it.lowercase() !in SECRET_WORDS } && !userAndPassword(run)

    /** Whether [run] is the base64 of printable text with a `:` in it. */
    private fun userAndPassword(run: String): Boolean {
        val decoded = runCatching { java.util.Base64.getDecoder().decode(run.dropLast(run.length % BASE64_GROUP)) }.getOrNull() ?: return false
        return ':'.code.toByte() in decoded && decoded.all { it in ' '.code..'~'.code }
    }

    /** Base64 comes in groups of four; what is left of a cut-off one says nothing. */
    private const val BASE64_GROUP = 4

    /** What [SecretScrubber.BEARER] takes for a value. */
    private val RUN = Regex("""[A-Za-z0-9._~+/=\-]++""")

    /** The longest run of words looked at. */
    private const val LONGEST = 60

    /** How far before the scheme a header's name may start. */
    private const val NAME_REACH = 48

    /** Words of letters, a capital only at the start or where a name joins two (`JavaScript`), joined by `-` or `/`. Each has a vowel. */
    private val WORDS = Regex("""$WORD(?:[-/]$WORD)*+""")
    private const val VOWEL = """(?=[A-Z]?[a-z]{0,20}?[aeiouyAEIOU])"""
    private const val WORD = """$VOWEL[A-Z]?[a-z]{1,20}+(?:$VOWEL[A-Z][a-z]{2,20}+){0,2}+"""

    /**
     * What may follow a word of prose: `'s`, then punctuation and a space, a line break, a tag, another script or the end; or
     * a quote and what follows one in JSON or code. Anything else may carry on a value.
     */
    private val ENDS = Regex("""(?:'s)?+[!"')*,.:;?\]_`}]{0,4}+(?=[\s<]|\\[nrt"]|[^\x00-\x7F]|\z)|["'`][)\],;:}]""")

    /** A header's or credential's name, then what assigns it a value, right before the scheme. */
    private val AFTER_NAME = Regex("""(?i)(?:auth|authorization|authentication|token|secret|passw(?:or)?d|key|credentials?|headers?)[\\"'`\])]{0,4}\s{0,8}(?::=|=>|[:=,(])[\s\\"'`(\[]{0,12}$""")

    private val NAMES_SECRET = Regex("""(?i)secret|passw|passphrase|passcode|token|apikey|credential""")
    private val SECRET_WORDS = setOf(
        "secret", "secrets", "password", "passwords", "passwordless", "passphrase", "passphrases", "passcode", "passcodes", "token", "tokens", "tokenizer", "tokenization",
        "credential", "credentials",
    )

    private val AFTER_BEARER = setOf(
        "authentication", "authorisation", "authorization", "capability", "certificate", "certificates", "challenge", "challenges", "credential", "credentials", "document",
        "documents", "instrument", "instruments", "securities", "security",
    )
}
