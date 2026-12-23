package dev.locus.core.agent

/**
 * Which of [SecretScrubber]'s patterns could match a text, found in one pass (#906). Most text has none of the words a
 * pattern needs, and running about twenty patterns over it was most of the time a backup without keys took.
 *
 * A pattern is skipped only when it can't match: each of its matches holds, as written, one of its anchors (its words in
 * [ScrubAnchors.BY_PATTERN], and for the patterns that read a name and a value, the name with the `:`, `=` or space
 * after it). A pattern without anchors here always runs. `ScrubGuardTest` compares every result with all patterns run.
 */
internal object ScrubGuard {
    private fun followed(then: Then, words: List<String>) = words.map { it to then }

    /** `a` and `b` joined by `_`, `-` or nothing, as the patterns' `[_-]?` does. */
    private fun joined(a: String, b: String) = listOf("$a$b", "${a}_$b", "$a-$b")

    val CREDENTIAL_NAMES = joined("api", "key") + "authorization" + "password" + "passwd" + "secret" + joined("secret", "key") + "token" +
        joined("private", "key").flatMap { joined(it, "id") + it }

    private val ACCESS_KEYS = listOf("accesskey", "access_key")

    private val ANCHORS: Map<String, List<Pair<String, Then>>> = ScrubAnchors.BY_PATTERN.mapValues { (_, words) -> words.map { it.text to it.then } } + mapOf(
        SecretScrubber.BEARER.pattern to followed(Then.Space, listOf("bearer", "basic")),
        SecretScrubber.CREDENTIAL.pattern to followed(Then.Assigned, CREDENTIAL_NAMES),
        SecretScrubber.AWS_LABELLED.pattern to followed(Then.Assigned, ACCESS_KEYS + "sessiontoken" + "session_token" + "security-token"),
        SecretScrubber.AWS_SECRET_KEY.pattern to followed(Then.Assigned, ACCESS_KEYS),
    )

    private val PATTERNS = SecretScrubber.RULES.map { it.pattern }

    /** The bits of patterns nothing is known about: they always run. The Telegram token's anchor is its digits. */
    private val always = bits { it != SecretScrubber.TELEGRAM.pattern && ANCHORS[it].isNullOrEmpty() }

    private val machine = AnchorMachine(
        PATTERNS.flatMapIndexed { i, p -> ANCHORS[p].orEmpty().map { (text, then) -> Anchor(text, then, 1 shl i) } },
        digitBits = bits { it == SecretScrubber.TELEGRAM.pattern },
        escapes = false,
    )

    private fun bits(which: (String) -> Boolean): Int = PATTERNS.foldIndexed(0) { i, bits, p -> if (which(p)) bits or (1 shl i) else bits }

    /** A bit for each of [SecretScrubber.RULES], by its place: 0 when it can't match [text]. */
    fun mayMatch(text: String): Int = always or machine.scan(text)
}
