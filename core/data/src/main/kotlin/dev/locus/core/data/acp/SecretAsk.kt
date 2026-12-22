package dev.locus.core.data.acp

import java.text.Normalizer

/** How sure Locus is that words ask for a password, token or key ([SecretAsk]). */
enum class SecretLevel {
    NONE,

    /**
     * Perhaps: a bare "key", "clave", "code" or "密", a password word in a language Locus isn't in ("Passwort",
     * "пароль", "パスワード"), or words mostly in a script the word lists don't cover. Voice mode takes no spoken answer
     * to such a question unless it is a pure choice; the card isn't masked ("Which key binding?").
     */
    MAYBE,

    /** Surely: the card masks the field and warns, and voice mode never takes the answer. */
    CERTAIN,
}

/**
 * Whether a question's words ask for a secret, in English, Spanish, Portuguese and Chinese whatever the app's own language
 * is, and in mixed text ("Ingresa tu API key", "请输入 GitHub token"). The text is normalised first: case, accents
 * ("contrasena"), full-width forms, zero-width and other format characters, separators, and camelCase or snake_case
 * field names ("dbPassword", "api_key", "claveAcceso"). Everything the earlier English pattern matched still matches
 * ([LEGACY]). Every pattern is a list of words, so a check is linear in the text.
 */
object SecretAsk {

    /** The surest level any of [texts] reaches. */
    fun level(texts: Iterable<String?>): SecretLevel = texts.filterNotNull().maxOfOrNull(::level) ?: SecretLevel.NONE

    fun level(text: String): SecretLevel {
        val words = normalize(text)
        return when {
            LEGACY.containsMatchIn(text) || LEGACY.containsMatchIn(plain(text)) || CERTAIN.containsMatchIn(words) -> SecretLevel.CERTAIN
            MAYBE.containsMatchIn(words) || unfamiliarScript(text) -> SecretLevel.MAYBE
            else -> SecretLevel.NONE
        }
    }

    /** [text] with full-width letters and digits as ASCII and format characters gone, nothing else changed. */
    private fun plain(text: String): String = buildString(text.length) {
        for (raw in text) fullWidth(raw).takeIf { Character.getType(it) != Character.FORMAT.toInt() }?.let(::append)
    }

    /**
     * [text] as the patterns read it: full-width letters and digits as ASCII, format characters (zero-width spaces and
     * joiners, soft hyphens) gone, camelCase split ("dbPassword" → "db password"), lower case, Latin accents gone, and
     * anything that isn't a letter or a digit a single space. A Latin word or a number written against a Chinese one
     * ("你的key是什么", "输入PIN码") is a word of its own.
     */
    fun normalize(text: String): String {
        val split = StringBuilder(text.length + EXTRA)
        var previous = ' '
        for ((i, raw) in text.withIndex()) {
            val c = fullWidth(raw)
            if (Character.getType(c) == Character.FORMAT.toInt()) continue
            val next = text.getOrNull(i + 1)?.let(::fullWidth) ?: ' '
            val hump = c.isUpperCase() && (previous.isLowerCase() || (previous.isUpperCase() && next.isLowerCase()))
            if (hump) split.append(' ')
            split.append(c)
            previous = c
        }
        val lower = split.toString().lowercase(java.util.Locale.ROOT)
        val bare = Normalizer.normalize(COMBINING.replace(Normalizer.normalize(lower, Normalizer.Form.NFD), ""), Normalizer.Form.NFC)
        return HAN_EDGE.replace(NOT_WORD.replace(bare, " "), " ").trim()
    }

    /** Most of [text]'s letters are in a script other than Latin and Han, which the word lists don't cover. */
    fun unfamiliarScript(text: String): Boolean {
        var known = 0
        var other = 0
        for (c in text) {
            if (!c.isLetter()) continue
            when (Character.UnicodeScript.of(c.code)) {
                Character.UnicodeScript.LATIN, Character.UnicodeScript.HAN -> known++
                else -> other++
            }
        }
        return other >= MIN_LETTERS && other > known
    }

    private fun fullWidth(c: Char): Char = if (c in FULL_WIDTH) c - FULL_WIDTH_OFFSET else c

    private const val EXTRA = 8
    private const val MIN_LETTERS = 3
    private val FULL_WIDTH = '\uFF01'..'\uFF5E'
    private const val FULL_WIDTH_OFFSET = 0xFEE0
    private val COMBINING = Regex("[\\u0300-\\u036F]")
    private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

    /** Between a Han character and a Latin letter or a digit, either way round. */
    private val HAN_EDGE = Regex("(?<=[\\u3400-\\u9FFF])(?=[a-z0-9])|(?<=[a-z0-9])(?=[\\u3400-\\u9FFF])")

    /** The English pattern Locus used before (AcpElicitField.SECRET), on the text as it is and [plain]. */
    private val LEGACY = Regex(
        """pass(word|phrase|code)|\bpwd\b|token|secret|(api|access|private)[ _-]?key|credential|\bpin\b|\botp\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Word edges as explicit ranges (Latin with accents, Cyrillic, digits): ICU and the JVM disagree on `\b` and `\w`
     * next to Han, and [normalize] already puts a space between Han and a Latin word.
     */
    private const val LETTER = """a-z0-9\u00DF-\u024F\u0400-\u04FF"""
    private const val START = """(?<![$LETTER])"""
    private const val END = """(?![$LETTER])"""

    /** Words that ask for a secret, on [normalize]d text. */
    private val CERTAIN = Regex(
        "$START(?:" +
            // English.
            "pass ?(?:word|phrase|code)s?|passwd|pwd|pin|otp|tokens?|secrets?|credentials?" +
            "|(?:api|access|private|secret|auth) ?keys?" +
            "|(?:verification|one ?time|recovery|backup|access|2fa|mfa) (?:codes?|代码|验证码)" +
            "|one ?time password|(?:seed|recovery|mnemonic) phrases?|jwt|cvv|cvc" +
            // Spanish.
            "|contrasenas?|claves? (?:de (?:la )?)?(?:acceso|api)|claves? (?:secretas?|privadas?)|credencial(?:es)?" +
            "|codigos? (?:de )?(?:verificacion|acceso)|frases? (?:de contrasena|semilla|(?:de )?recuperacion)" +
            // Portuguese.
            "|senhas?|palavras? ?passe|chaves? (?:de |da |do )?(?:acesso|api)|chaves? (?:privadas?|secretas?)|credenciais" +
            "|codigos? (?:de )?(?:verificacao|acesso)|frases? (?:semente|(?:de )?recuperacao)" +
            ")$END" +
            // Chinese, written without spaces.
            "|密码|口令|令牌|密钥|私钥|秘钥|凭据|凭证|验证码|访问码|助记词|通行码|动态码|校验码|恢复短语|授权码|安全码",
    )

    /**
     * Words that may ask for one: a bare key or code, codes, keys and strings that also name a part of a program
     * ("the authentication code", "Which SSH key?", "the connection string"), 2FA alone, and password words in other
     * languages.
     */
    private val MAYBE = Regex(
        "$START(?:pass|keys?|claves?|llaves?|chaves?|codes?|codigos?|2fa|mfa|connection strings?|cadenas? de conexion|strings? de conexao" +
            "|mot de passe|passwort|kennwort|wachtwoord|haslo|hasło|sifre|parola|пароль|ключ|код)$END" +
            "|密|连接字符串|パスワード|暗証番号|비밀번호|암호",
    )
}
