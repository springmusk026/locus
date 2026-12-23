package dev.locus.feature.chat

/**
 * Opaque tokens in what Locus says aloud ([SpeechSecrets]): words that look like a password or a key, by their shape.
 *
 * - A single word of letters and digits that switches between them at least four times (`Tr0ub4dor9`, `a8f3k2m9x1`),
 *   except a short hex string (a commit), a duration (`1h30m`), a size (`1920x1080`) or an API version (`v1beta1`).
 *   Names switch fewer times: `PostgreSQL16`, `python3`, `iPhone15`, `utf8mb4`, `Base64EncodedStringV2`.
 * - A single word with `!@#$%^&*~` inside it, letters and digits too, no dot, and shaped like a password
 *   (`P@ssw0rd!`, `Admin@123`, `Summer!2024`; not `HEAD~1`, `react@18` or `user@host01`) ([symbolWord]).
 * - Each piece of a word between `:`, `/`, `=` and `_`, and after a one-letter flag, checked the same way ([pieces]).
 * - Inside any word, a run of 16 or more base64 characters that switches between letters and digits at least six
 *   times (seven runs), or 20 or more whose letters are rarely vowels (random, not words): a key. Names joined by `-`, `.` or `_`
 *   (`Llama-3.1-8B-Instruct`, `Qwen3-Coder-480B`) are runs of their own, each short.
 * - A whole word that is a price in dollars, pesos or reais is said ([PRICE]): a known prefix or code with `$` and a
 *   number (`US$450`, `R$1500/mês`, `450$US`, `HK$500~600`). `XY$1234` and `admin:US$4500` still go.
 *
 * Words are runs between spaces, Han, kana, Hangul and full-width punctuation, so a key inside Chinese is found too.
 * Each word is read once, so the whole check is linear in the text.
 */
internal object SpeechTokens {

    fun clean(text: String, label: String): String = WORD.replace(text) { m -> word(m.value, label) }

    /**
     * A value after a credential's name ([SpeechSecrets]) looks like one: letters and digits both (`hunter2`), a symbol
     * inside, a number of four digits or more after a password's or a code's name ([numeric]), or anything quoted of
     * four characters or more. A plain word ("wrong", "expired", "incorrecta") isn't one.
     */
    fun valueLike(value: String, numeric: Boolean, quoted: Boolean): Boolean {
        if (value.length < MIN_VALUE) return false
        val letters = value.any { it.isLetter() }
        val digits = value.any { it.isDigit() }
        return when {
            quoted -> true
            // A number with k, M or a unit ("200k", "4096MB") is an amount, not a value.
            digits && letters -> !AMOUNT.matches(value)
            digits -> numeric && value.all { it.isDigit() }
            else -> symbolInside(value) && letters
        }
    }

    /** [token] with its core said as [label] when it's a secret, or with each key-like run in it so. */
    private fun word(token: String, label: String): String {
        val lead = token.takeWhile { it in LEADING }
        val trail = token.drop(lead.length).takeLastWhile { it in TRAILING }
        val core = token.substring(lead.length, token.length - trail.length)
        return when {
            core.isEmpty() || core == label -> token
            PRICE.matches(core) -> token
            passwordWord(core) -> lead + label + trail
            else -> lead + pieces(core, label) + trail
        }
    }

    /**
     * [core] with each piece between `:`, `/`, `=` and `_`, after a one-letter flag (`-pTr0ub4dor9`), that looks like a
     * password as [label], then key-like runs. Pieces joined by `-` aren't split (`Llama-3.1-8B` stays a name).
     */
    private fun pieces(core: String, label: String): String {
        val flag = FLAG.find(core)?.value.orEmpty()
        val split = PIECE.replace(core.substring(flag.length)) { m -> if (passwordWord(m.value)) label else m.value }
        return flag + if (split.length < MIN_RUN) split else keyRuns(split, label)
    }

    /** One word that looks like a password: letters and digits switching often, or a symbol inside. */
    private fun passwordWord(core: String): Boolean {
        val letters = core.any { it in 'a'..'z' || it in 'A'..'Z' }
        val digits = core.any { it in '0'..'9' }
        if (core.length !in MIN_WORD..MAX_WORD || !letters || !digits) return false
        val alnum = core.all { it.isAsciiAlnum() }
        val switches = alnum && runs(core) >= MIN_WORD_RUNS && !NAMED_SHAPE.matches(core) && !SHORT_HEX.matches(core)
        return switches || (!alnum && symbolWord(core))
    }

    /**
     * Letters, digits and a symbol inside, no dot, and one of: `!`, `$` or `#` inside (`Summer!2024`, `dragon$99x`), a word,
     * `@` and three digits or more (`Admin@123`), or a piece between symbols with a third run or a camel hump
     * (`P@ssw0rd`). `HEAD~1`, `react@18`, `PR#4521`, `user@host01` and `4K@60Hz` are said.
     */
    private fun symbolWord(core: String): Boolean {
        val shaped = '.' !in core && core.all { it.isAsciiAlnum() || it in SYMBOLS } && symbolInside(core)
        if (!shaped || NAME_AND_NUMBER.matches(core)) return false
        return STRONG_SYMBOL.containsMatchIn(core) || WORD_AT_NUMBER.matches(core) || core.split(*SYMBOLS.toCharArray()).any(::mixed)
    }

    /** A piece between symbols with a third run of letters or digits, or a camel hump. */
    private fun mixed(piece: String): Boolean =
        runs(piece) >= SYMBOL_PIECE_RUNS || (1 until piece.length).any { piece[it - 1].isLowerCase() && piece[it].isUpperCase() }

    /** [core] with every key-like run of base64 characters in it as [label]. */
    private fun keyRuns(core: String, label: String): String = RUN.replace(core) { m -> if (keyLike(m.value)) label else m.value }

    private fun keyLike(run: String): Boolean {
        val letters = run.filter { it.isLetter() }
        val digits = run.length - letters.length - run.count { it in "+=" }
        val vowels = letters.count { it.lowercaseChar() in VOWELS }
        val rare = run.length >= MIN_RARE && letters.isNotEmpty() && vowels * RARE_DIVISOR < letters.length
        val switching = digits >= 2 && letters.length >= 2 && runs(run) >= MIN_KEY_RUNS
        return switching || (rare && (digits > 0 || caseSwitches(letters) >= MIN_CASE_SWITCHES))
    }

    /** How many runs of letters and of digits [s] has: `Tr0ub4dor9` has six. */
    fun runs(s: String): Int {
        var count = 0
        var last = 0
        for (c in s) {
            val kind = if (c.isDigit()) 1 else if (c.isLetter()) 2 else continue
            if (kind != last) count++
            last = kind
        }
        return count
    }

    /** A symbol between two letters or digits. */
    private fun symbolInside(s: String): Boolean =
        (1 until s.length - 1).any { i -> s[i] in SYMBOLS && s[i - 1].isLetterOrDigit() }

    private const val MIN_VALUE = 4
    private const val MIN_WORD = 6
    private const val MAX_WORD = 64
    private const val MIN_WORD_RUNS = 5
    private const val SYMBOL_PIECE_RUNS = 3
    private val FLAG = Regex("""^-[A-Za-z](?=[A-Za-z0-9])""")
    private val PIECE = Regex("""[^:/=_]++""")

    /** A number with a unit: `200k`, `4096MB`, `1.5h`. */
    private val AMOUNT = Regex("""\d{1,12}+(?:[.,]\d{1,6}+)?(?:[kKmMgGtT]?i?[bB]|[kKmMgG]|ms|min|[shx]|px|dp|th|%)""")

    /** What isn't a password though a symbol is inside: `HEAD~1`, `x^2`, a package's version (`react@18`), `PR#4521`. */
    private val NAME_AND_NUMBER = Regex("""[A-Za-z]++(?:[~^][0-9]++|@[0-9]{1,2}+)|(?i:pr|mr|gh|issues?|bug|ticket|pull|task|build|run)#[0-9]++""")

    /** `!`, `$` or `#` between letters and digits, which names and code seldom have. */
    private val STRONG_SYMBOL = Regex("""[A-Za-z0-9][!$#]++[A-Za-z0-9]""")

    /** Prefixes really written before `$` (upper case, and `us` and `r`), and ISO dollar, peso and real codes. */
    private const val DOLLAR_PREFIX = "USD|CAD|AUD|NZD|HKD|SGD|TWD|BRL|MXN|ARS|CLP|COP|UYU|DOP" +
        "|US|U|CA|C|CDN|CAN|A|AU|NZ|HK|S|SG|NT|R|BR|MX|MEX|AR|CL|CO|COL|UY|RD|J|JM|TT|BZ|BB|BS|BD|FJ|GY|NA|N|EC|MOP|us|r"

    /** Codes of two or three letters written after the amount: `450$US`, `1500$CAD`. */
    private const val DOLLAR_CODE = "USD|CAD|AUD|NZD|HKD|SGD|TWD|BRL|MXN|ARS|CLP|COP|UYU|DOP" +
        "|US|CA|CDN|CAN|AU|NZ|HK|SG|NT|BR|MX|MEX|AR|CL|CO|COL|UY|RD|JM|TT|BZ|BB|BS|BD|FJ|GY|NA|EC|MOP"

    /** A whole number without a leading zero, then perhaps a magnitude: `450`, `5k`, `2bn`, `3mil`. */
    private const val PRICE_NUMBER = """[1-9][0-9]{0,8}+(?:bn|mn|mil|mi|[kKmMBT])?"""
    private const val PRICE_AMOUNT = """(?:(?:$DOLLAR_PREFIX)[$]$PRICE_NUMBER|$PRICE_NUMBER[$](?:$DOLLAR_CODE))"""

    /** A price: `US$450`, `~R$1500`, `US$450~500`, `US$450/R$2400`, `R$1500/mês`, `US$450/user/month`. */
    private val PRICE = Regex("""~?$PRICE_AMOUNT(?:[~/=](?:$PRICE_AMOUNT|$PRICE_NUMBER)){0,3}+(?:/[\p{L}\-]{1,20}+){0,2}+""")

    /** `Admin@123`: a word and three digits or more. */
    private val WORD_AT_NUMBER = Regex("""[A-Za-z]++@[0-9]{3,}+""")
    private const val MIN_RUN = 16
    private const val MIN_RARE = 20
    private const val RARE_DIVISOR = 4
    private const val MIN_KEY_RUNS = 7
    private const val MIN_CASE_SWITCHES = 8
    private const val SYMBOLS = "!@#$%^&*~"
    private const val VOWELS = "aeiouy"
    private const val LEADING = "(\"'«“‘[{<`*_"
    private const val TRAILING = ")\"'»”’]}>.,;:!?…`*_"

    /** Runs between spaces, Han, kana, Hangul, and CJK and full-width punctuation. */
    private val WORD = Regex("""[^\s\u1100-\u11FF\u3000-\u30FF\u3130-\u318F\u3400-\u4DBF\u4E00-\u9FFF\uAC00-\uD7AF\uF900-\uFAFF\uFF00-\uFFEF]++""")

    /** A run of base64 characters, 16 or more. */
    private val RUN = Regex("""[A-Za-z0-9+=]{16,}+""")

    /** `1h30m`, `2d4h`, `1920x1080`, `v1beta1`, `v2alpha3`: shapes that switch often and are no secret. */
    private val NAMED_SHAPE = Regex("""(?:\d{1,4}+(?:ms|min|[dhmswy]))++|\d{1,5}+(?:x\d{1,5}+)++|v\d{1,3}+(?:alpha|beta|rc)\d{0,3}+""")

    /** A commit's short hash. */
    private val SHORT_HEX = Regex("""[0-9a-f]{7,12}+|[0-9A-F]{7,12}+""")
}

private fun Char.isAsciiAlnum(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

/** How often [letters] switch between upper and lower case. */
private fun caseSwitches(letters: String): Int = letters.zipWithNext().count { (a, b) -> a.isUpperCase() != b.isUpperCase() }
