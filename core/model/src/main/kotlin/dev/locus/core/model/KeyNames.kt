package dev.locus.core.model

/** What a name (a flag's, a variable's, a header's, a JSON member's or a query parameter's) says about its value. */
enum class NameKind {
    /** A credential's name (`--api-key`, `DB_PASSWORD`, `Authorization`, `--pin`): its value goes, a plain number too. */
    KEY,

    /** `auth`, `session`, `code`, `key`: a mode such as `none` or `stdio` stays, anything else goes. */
    AMBIGUOUS,

    /** Anything else: the value is still read as a word of its own (an address, a key-shaped word, JSON). */
    PLAIN,
}

/**
 * The name rules of a backup without keys (#827, #833) and of an approval card, after `SecretScrubber`'s: a name is a credential's when it
 * ends in a credential's word (`token`, `secret`, `password`, `api_key`…), so `--max-tokens`, `--tokenizer` and
 * `--token-limit` aren't, and a name ending in `-file`, `-path`, `-env`, `-name`, `-url`, `-id` and the like names
 * where a key is, not the key (`--api-key-file /run/k`). Words are split at `-`, `_`, `.` and camel case.
 */
object KeyNames {
    /** The members that name a pair's `value`: `{"name": "X-API-Key", "value": "…"}`. */
    val PAIR_NAMES = listOf("name", "key", "header")

    /** Whether a value called [name] is to be treated as a secret on screen; `key` and `code` are mostly ordinary words there (a program is a `code`). */
    fun holdsSecret(name: String): Boolean = when (of(name)) {
        NameKind.KEY -> true
        NameKind.AMBIGUOUS -> words(name).last() in SIGN_INS
        NameKind.PLAIN -> false
    }

    private val SIGN_INS = setOf("auth", "session")

    /** The last word of a credential's name. */
    private val CREDENTIAL_WORDS = setOf(
        "token", "secret", "password", "passwd", "passphrase", "pwd", "pass", "apikey", "authorization", "cookie", "cookies",
        "pin", "otp", "totp", "sig", "signature", "sid", "sessionid", "bearer", "credential", "credentials", "cvv", "cvc",
        "passcode", "pat", "jwt", "privatekey", "secretkey", "accesskey",
    )

    /** A one-word name ending in one of these is a credential's too: `githubtoken`, `xapikey`, `dbpassword`. */
    private val CREDENTIAL_ENDINGS = listOf(
        "token", "secret", "password", "passwd", "passphrase", "apikey", "authorization", "cookie", "signature", "credential",
        "credentials", "sessionid", "passcode", "privatekey", "secretkey", "accesskey",
    )

    /** A name ending in one of these says where or what a value is, not the value: `--api-key-file`, `--token-url`. */
    private val REFERENCE_WORDS = setOf(
        "file", "files", "path", "env", "name", "url", "uri", "dir", "id", "var", "type", "mode", "kind", "length", "size",
        "limit", "count", "max", "min", "timeout", "ttl", "format", "prefix", "endpoint", "host", "port", "header", "headers",
        "audience", "jar", "algorithm", "alg", "version", "seconds", "secs", "minutes", "issuer", "scope", "scopes", "expiry",
        "expires", "encoding", "provider", "enabled", "budget", "window",
    )

    /** After a credential's word, these still name the credential: `token_value`, `secret_b64`. */
    private val VALUE_WORDS = setOf("value", "data", "string", "text", "raw", "b64", "base64", "hex")

    /** A `-key` that isn't a secret's. */
    private val NOT_SECRET_KEYS = setOf("public", "pub", "sort", "primary", "partition", "foreign", "hot", "short", "shortcut", "cache", "idempotency")

    /** A `-code` that is one: `--auth-code`, `--otp-code`. Any other (`--exit-code`, `--country-code`) is a plain name. */
    private val CODE_WORDS = setOf(
        "auth", "access", "otp", "totp", "mfa", "verification", "verify", "pairing", "invite", "login", "sms", "oauth", "device",
        "activation", "recovery", "backup", "security", "secret", "one", "time", "authorization", "confirmation",
    )

    private val AMBIGUOUS_WORDS = setOf("auth", "session", "code", "key")

    private val WORD_BREAK = Regex("""(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[^A-Za-z0-9]++""")

    /** [name]'s words, lowercase: `--api-key-file` is `api`, `key`, `file`; `apiKey` is `api`, `key`. */
    fun words(name: String): List<String> =
        name.split(WORD_BREAK).map { it.lowercase().trimEnd { c -> c.isDigit() } }.filter { it.isNotEmpty() }

    fun of(name: String): NameKind {
        val words = words(name)
        val last = words.lastOrNull() ?: return NameKind.PLAIN
        val before = words.getOrNull(words.size - 2)
        return when {
            words.joinToString("_") in HARMLESS -> NameKind.PLAIN
            last in REFERENCE_WORDS || last in VALUE_WORDS -> suffix(last, before, words)
            // A credential's word anywhere: `GITHUB_TOKEN_RO`, `API_KEY_2`, `--password2`, `--card-number`.
            named(words) -> NameKind.KEY
            last == "key" -> key(before)
            last == "code" -> if (before == null || before in CODE_WORDS) NameKind.AMBIGUOUS else NameKind.PLAIN
            last in AMBIGUOUS_WORDS -> NameKind.AMBIGUOUS
            else -> NameKind.PLAIN
        }
    }

    /** `--api-key-file` names where a key is; `session_id` and `token_value` are still a credential's. */
    private fun suffix(last: String, before: String?, words: List<String>): NameKind = when {
        last == "id" && before == "session" -> NameKind.KEY
        last in VALUE_WORDS && (words.dropLast(1).any(::credential) || pairs(words.dropLast(1))) -> NameKind.KEY
        else -> NameKind.PLAIN
    }

    private fun named(words: List<String>): Boolean = words.any(::credential) || pairs(words) ||
        (words.last() == "tokens" && words.getOrNull(words.size - 2) !in TOKEN_COUNTS)

    /** `api key`, `secret key`, `card number` anywhere in a name. */
    private fun pairs(words: List<String>): Boolean =
        words.zipWithNext().any { (a, b) -> (b == "key" && a in KEY_KINDS) || (a == "card" && b == "number") }

    private fun key(before: String?): NameKind = when (before) {
        null -> NameKind.AMBIGUOUS
        in NOT_SECRET_KEYS -> NameKind.PLAIN
        else -> NameKind.KEY
    }

    private fun credential(word: String): Boolean = word in CREDENTIAL_WORDS || CREDENTIAL_ENDINGS.any { word.endsWith(it) } ||
        (SHORT_ENDINGS.any { word.endsWith(it) && word.length > it.length } && word !in ORDINARY)

    private val KEY_KINDS = setOf("api", "access", "private", "secret")

    /** `dbpass`, `rootpwd`, `simpin`; not when the whole word is an ordinary one ([ORDINARY]). */
    private val SHORT_ENDINGS = listOf("pass", "pwd", "pin")
    private val ORDINARY = setOf(
        "bypass", "compass", "surpass", "overpass", "underpass", "trespass", "encompass", "spin", "backspin", "topspin",
        "tailspin", "hairpin", "linchpin", "kingpin", "tiepin", "pushpin", "unpin",
    )

    /** Before `tokens`, these make it a count: `--max-tokens`, `--prompt-tokens`. */
    private val TOKEN_COUNTS = setOf("max", "min", "num", "new", "total", "input", "output", "prompt", "completion", "context", "reserve", "budget")

    /** Names with a credential's word that are counts or settings of a model's tokens, or where "pass" is a verb. */
    private val HARMLESS = setOf(
        "max_tokens", "max_new_tokens", "max_output_tokens", "tokenizer", "token_limit", "token_count", "num_tokens",
        "max_token", "tokens_limit", "pass_environment", "pass_through",
    )
}
