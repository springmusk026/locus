package dev.locus.core.agent

import dev.locus.core.model.SplitSecrets

/**
 * A cheap first look before [SecretScrubber] and [AuditRedactor] read a text: could anything they replace be in it?
 * Most text holds no key, and the scrubber runs about twenty patterns, so a backup without keys (#847) asks this first
 * and leaves a text it says no to as it is, unparsed.
 *
 * It never says no where a scrub would change the text. Every pattern has anchors ([BY_PATTERN]), words every match of
 * it contains (case is ignored): `bearer`, `key`, `token`, `sk-`, `eyJ`, `://`… The Activity log's own rules have
 * theirs ([REDACTOR]). Each vault value adds its longest run of printable ASCII characters other than `"`, `\` and `/`, which JSON escaping
 * can't change; a value without such a run of [MIN_RUN] makes every text a yes. So does text with a `\u` or `\/` escape, a
 * character a person can't see ([SplitSecrets]), a letter Android's case folding matches ([UNICODE_FOLDS]), and a run
 * of eight or more digits before `:` (a Telegram bot token).
 * One pass over the text, whatever the number of anchors (an Aho-Corasick automaton over ASCII).
 */
class ScrubAnchors(known: Collection<String> = emptyList()) {
    private val runs: List<String> = known.flatMap { SecretScrubber.candidates(it) }.filter { it.isNotBlank() }.map(::longestRun)

    /** A vault value with no run long enough to look for: every text may hold it. */
    private val always = runs.any { it.length < MIN_RUN }

    private val machine = Machine(FIXED + runs.filter { it.length >= MIN_RUN }.map { Anchor(it) })

    /** False only when neither [SecretScrubber.scrub] nor [AuditRedactor] would change [text], or any JSON it is part of. */
    fun mayHold(text: String): Boolean = always || machine.finds(text) || SplitSecrets.hasInvisible(text)

    /** A word to look for; [bounded] ones only where no ASCII letter, digit or `_` touches them on either side. */
    internal class Anchor(text: String, val bounded: Boolean = false) {
        val text: String = text.lowercase()
    }

    /** The anchors as one automaton: a state per prefix, each with its next state for every ASCII character. */
    private class Machine(anchors: List<Anchor>) {
        private val next = mutableListOf(IntArray(ASCII))
        private val ends = mutableListOf<List<Anchor>>(emptyList())

        init {
            anchors.forEach(::add)
            link()
        }

        private fun add(anchor: Anchor) {
            var state = 0
            for (c in anchor.text) {
                val code = c.code.takeIf { it < ASCII } ?: return
                if (next[state][code] == 0) {
                    next += IntArray(ASCII)
                    ends += emptyList<Anchor>()
                    next[state][code] = next.size - 1
                }
                state = next[state][code]
            }
            ends[state] = ends[state] + anchor
        }

        /** Breadth first, each state's missing moves become its longest proper suffix's, and it ends what that one ends. */
        private fun link() {
            val fail = IntArray(next.size)
            val queue = ArrayDeque<Int>()
            for (code in 0 until ASCII) next[0][code].takeIf { it != 0 }?.let(queue::addLast)
            while (queue.isNotEmpty()) {
                val state = queue.removeFirst()
                ends[state] = ends[state] + ends[fail[state]]
                for (code in 0 until ASCII) {
                    val to = next[state][code]
                    if (to == 0) {
                        next[state][code] = next[fail[state]][code]
                    } else {
                        fail[to] = next[fail[state]][code]
                        queue.addLast(to)
                    }
                }
            }
        }

        fun finds(text: String): Boolean {
            var state = 0
            var digits = 0
            var found = false
            var i = 0
            while (!found && i < text.length) {
                val c = text[i]
                found = (c == ':' && digits >= TELEGRAM_DIGITS) || always(text, i, c)
                digits = if (c in '0'..'9') digits + 1 else 0
                val code = (if (c in 'A'..'Z') c + CASE else c).code
                state = if (code < ASCII) next[state][code] else 0
                found = found || ends[state].any { !it.bounded || bounded(text, i, it.text.length) }
                i++
            }
            return found
        }

        /** A `\u` or `\/` escape, or a letter Android's case folding matches: always looked at. */
        private fun always(text: String, i: Int, c: Char): Boolean =
            c in UNICODE_FOLDS || (c == '\\' && text.getOrNull(i + 1).let { it == 'u' || it == 'U' || it == '/' })

        private fun bounded(text: String, end: Int, length: Int): Boolean =
            !word(text.getOrNull(end - length)) && !word(text.getOrNull(end + 1))

        /** ASCII only: a pattern's `\b` sees at least these boundaries, so a bounded anchor is never missed. */
        private fun word(c: Char?) = c != null && (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_')
    }

    companion object {
        /** A vault value's run shorter than this is too common to look for: its value makes every text a yes. */
        const val MIN_RUN = 4

        private const val ASCII = 128
        private const val CASE = 'a' - 'A'
        private const val TELEGRAM_DIGITS = 8

        /** The longest run of printable ASCII characters JSON never escapes in [value]. */
        internal fun longestRun(value: String): String =
            RUN.findAll(value).maxByOrNull { it.value.length }?.value.orEmpty()

        /** Printable ASCII JSON never escapes: everything but a quote, a backslash and a slash (`\/`, which is always looked at). */
        private val RUN = Regex("""[!#-.0-\[\]-~]+""")

        /**
         * Letters a case-insensitive pattern matches on Android, whose regex folds case across Unicode, but this automaton
         * doesn't: the long s (U+017F, as `s`) and the Kelvin sign (U+212A, as `k`). Text with either is always looked at.
         */
        private val UNICODE_FOLDS = charArrayOf('\u017F', '\u212A')

        private fun words(vararg text: String) = text.map { Anchor(it) }

        /**
         * For each of [SecretScrubber.RULES], by its pattern, words every match contains. The Telegram token's is the
         * run of digits before `:`, which [Machine.finds] counts itself.
         */
        internal val BY_PATTERN: Map<String, List<Anchor>> = mapOf(
            SecretScrubber.BEARER.pattern to words("bearer", "basic"),
            SecretScrubber.CREDENTIAL.pattern to words("key", "authorization", "passw", "secret", "token"),
            SecretScrubber.AWS_LABELLED.pattern to words("secret", "token"),
            SecretScrubber.AWS_SECRET_KEY.pattern to words("secret"),
            SecretScrubber.SK_KEY.pattern to words("sk-"),
            """\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}+\b""" to words("ghp_", "gho_", "ghu_", "ghs_", "ghr_"),
            """\bgithub_pat_[A-Za-z0-9_]{20,}+\b""" to words("github_pat_"),
            """\bxox[abprs]-[A-Za-z0-9\-]{10,}+""" to words("xox"),
            SecretScrubber.XAPP.pattern to words("xapp-"),
            """https://hooks\.slack\.com/(?:services|workflows|triggers)/[A-Za-z0-9/_\-]{10,}+""" to words("hooks.slack.com"),
            SecretScrubber.GOOGLE_API_KEY.pattern to words("aiza"),
            """\bya29\.[A-Za-z0-9_\-]{20,}+""" to words("ya29."),
            SecretScrubber.TELEGRAM.pattern to emptyList(),
            """\bgsk_[A-Za-z0-9]{20,}+""" to words("gsk_"),
            """\bhf_[A-Za-z0-9]{20,}+""" to words("hf_"),
            """\bglpat-[A-Za-z0-9_\-]{20,}+""" to words("glpat-"),
            SecretScrubber.PK_RK.pattern to words("pk-", "rk-"),
            SecretScrubber.STRIPE_KEY.pattern to words("k_live_", "k_test_"),
            SecretScrubber.PRIVATE_KEY.pattern to words("private key"),
            SecretScrubber.TRUNCATED_PRIVATE_KEY.pattern to words("private key"),
            SecretScrubber.JWT.pattern to words("eyj"),
            SecretScrubber.AWS_KEY_ID.pattern to words("akia", "asia", "abia", "acca"),
            SecretScrubber.BEDROCK_API_KEY.pattern to words("absk", "bedrock-api-key-"),
        )

        /** What [AuditRedactor] adds: its query and address rules, the names of keys it redacts, and form fields. */
        internal val REDACTOR: Map<String, List<Anchor>> = mapOf(
            AuditRedactor.QUERY_SECRET.pattern to QUERY_NAMES.flatMap { listOf(Anchor("?$it="), Anchor("&$it=")) },
            AuditRedactor.URL_PASSWORD.pattern to words("://"),
            // kindOfKey: words anywhere in a key, and the whole-key names, which end at the key's quote (`"pin"`, `\"pin\"`).
            "kindOfKey" to words("authorization", "cookie", "passw", "passphrase", "card", "token", "secret", "key", "credential", "signature", "session") +
                listOf("pass", "pin", "otp", "cvv", "cvc", "sig").flatMap { listOf(Anchor("$it\""), Anchor("$it\\")) },
            "formField" to words("passw", "passcode", "one-time", "one time", "cvv", "cvc", "card", "security code") +
                listOf(Anchor("pin", bounded = true), Anchor("otp", bounded = true)),
        )

        private val QUERY_NAMES get() = listOf(
            "access_token", "refresh_token", "id_token", "token", "api_key", "apikey", "key", "secret", "client_secret", "sig",
            "signature", "password", "pass", "auth", "code", "session", "sid", "x-amz-signature", "x-amz-credential",
        )

        /** A connector's whole definition in a call's arguments, cleaned as a connector file is (core/data). */
        private val CONNECTOR = words("connector_json")

        private val FIXED: List<Anchor> = BY_PATTERN.values.flatten() + REDACTOR.values.flatten() + CONNECTOR
    }
}
