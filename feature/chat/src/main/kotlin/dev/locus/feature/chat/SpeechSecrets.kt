package dev.locus.feature.chat

import dev.locus.core.agent.SecretScrubber
import java.util.concurrent.ConcurrentHashMap

/**
 * Credentials out of what Locus says aloud (docs/design/voice-mode.md, "What is never said"): every pattern of
 * [SecretScrubber], and what only matters for speech. A URL's user and password in any scheme
 * (`postgresql://admin:pw@host`) and key-like query values; opaque tokens ([SpeechTokens]: long key-like runs, and single
 * words that look like a password, such as `Tr0ub4dor9`); and a value after a credential's name in prose, in English,
 * Spanish, Portuguese and Chinese ("the password is hunter2", "la contraseña es hunter2", "密码是 hunter2"). Each becomes
 * [clean]'s label, said in the app's language. Cleaning again changes nothing, so every layer may clean. Every pattern
 * is linear in the text (possessive or bounded, starting only where its first word does), and the scrubbers are built
 * once per label.
 */
internal object SpeechSecrets {

    /** [text] with every credential said as [label]. */
    fun clean(text: String, label: String = SpeechText.SECRET): String {
        if (text.isEmpty()) return text
        var out = visible(text)
        // The user and password go altogether, so the address stays one word, said as one ("link").
        out = USERINFO.replace(out, "$1")
        out = BARE_USERINFO.replace(out, "")
        out = QUERY.replace(out) { m -> queryValue(m, label) }
        out = scrubber(label).scrub(out)
        out = PROSE.replace(out) { m -> proseValue(m, label) }
        out = PROSE_ZH.replace(out) { m -> proseValue(m, label) }
        return SpeechTokens.clean(out, label)
    }

    /** One scrubber per label: its patterns are compiled once. */
    private fun scrubber(label: String): SecretScrubber = scrubbers.getOrPut(label) { SecretScrubber(patternLabel = label) }

    private val scrubbers = ConcurrentHashMap<String, SecretScrubber>()

    /**
     * Format characters (zero-width spaces and joiners, soft hyphens) gone and full-width letters and digits as ASCII:
     * a voice says neither differently, and a key split by one must still look like one.
     */
    private fun visible(text: String): String {
        if (text.none { Character.getType(it) == Character.FORMAT.toInt() || fullWidth(it) }) return text
        return buildString(text.length) {
            for (c in text) {
                when {
                    Character.getType(c) == Character.FORMAT.toInt() -> Unit
                    fullWidth(c) -> append(c - FULL_WIDTH_OFFSET)
                    else -> append(c)
                }
            }
        }
    }

    /** `?token=…`, `&sig=…`: the value of a key-like name, unless it is [label] already. */
    private fun queryValue(m: MatchResult, label: String): String {
        val (lead, name, value) = m.destructured
        val already = m.value.regionMatches(lead.length + name.length + 1, label, 0, label.length)
        val words = HUMP.replace(name, " ").lowercase(java.util.Locale.ROOT).split(' ', '-', '_', '.')
        return if (words.any { w -> w in KEY_WORDS || KEY_ENDINGS.any(w::endsWith) } && !already) "$lead$name=$label" else m.value
    }

    /** A credential word's value in prose, when it looks like one ([SpeechTokens.valueLike]); else as it was. */
    private fun proseValue(m: MatchResult, label: String): String {
        val (word, between, quote) = m.destructured
        val raw = m.groupValues[VALUE_GROUP]
        val value = raw.trimEnd { it in VALUE_TRAIL }
        val numeric = NUMERIC_WORD.containsMatchIn(word)
        val number = value.length >= MIN_DIGITS && value.all { it in '0'..'9' }
        val like = SpeechTokens.valueLike(value, numeric, quoted = quote.isNotEmpty())
        val fits = when {
            // "The exit code is 1" and "the reset pin is GPIO0" are said; "your PIN is A1B2C3" isn't.
            CODE_WORD.matches(word) -> number && value.length <= MAX_DIGITS
            PIN_WORD.matches(word) -> number || (like && SpeechTokens.runs(value) >= MIN_PIN_RUNS)
            else -> like
        }
        return if (value.isEmpty() || !fits) m.value else word + between + quote + label + raw.substring(value.length)
    }

    /** Full-width digits and letters, which a voice reads as their ASCII forms. */
    private fun fullWidth(c: Char): Boolean = c in '\uFF10'..'\uFF19' || c in '\uFF21'..'\uFF3A' || c in '\uFF41'..'\uFF5A'

    private const val FULL_WIDTH_OFFSET = 0xFEE0

    /** Han characters (written without spaces), as ranges: Android's and the JVM's pattern syntax agree on these. */
    private const val HAN = """\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF"""

    /**
     * A user and password before `@host` with no scheme (`admin:pw@db.internal`): a run with a colon, starting where a
     * word does, its last `@` followed by a host. Removed with the `@`. Not a mail link, nor an image and its digest (`nginx:1.25@sha256:…`).
     */
    private val BARE_USERINFO = Regex("""(?<![A-Za-z0-9._%+/:@\-])(?!(?i:mailto):)[A-Za-z0-9._%+\-]{0,64}+:[^\s/:]{1,128}@(?!sha(?:256|512):)(?=[A-Za-z\[]|\d{1,3}\.)""")

    /**
     * A URL's user and password in any scheme: from `://` to the last `@` before the path, at most 256 characters on.
     * A scheme starts only where a run of its characters does.
     */
    private val USERINFO = Regex("""(?<![A-Za-z0-9+.\-])([A-Za-z][A-Za-z0-9+.\-]{0,30}+://)[^\s/?#]{1,256}@""")

    /** A query's name and value (`?api_key=…`, `&X-Amz-Signature=…`). */
    private val QUERY = Regex("""([?&;])([A-Za-z0-9_.\-]{1,60}+)=([^\s&#"'<>]{1,2000}+)""")
    /** A query name's words (split at `-`, `_`, `.` and camel case) that make its value a credential. */
    private val KEY_WORDS = setOf(
        "key", "apikey", "token", "secret", "signature", "sig", "credential", "credentials", "password", "passwd", "pwd", "pass",
        "auth", "session", "sid", "jwt", "otp", "code", "pin",
    )

    /** A query name written as one lowercase word: `accesstoken`, `jsessionid`, `secretkey`. */
    private val KEY_ENDINGS = listOf("token", "secret", "password", "passwd", "sessionid", "apikey", "secretkey", "accesskey", "privatekey", "signature")
    private val HUMP = Regex("""(?<=[a-z0-9])(?=[A-Z])""")

    /** A bare code's value is a number of [MIN_DIGITS] to [MAX_DIGITS] digits, nothing else. */
    private val CODE_WORD = Regex("code", RegexOption.IGNORE_CASE)
    private val PIN_WORD = Regex("pin码?", RegexOption.IGNORE_CASE)
    private const val MIN_PIN_RUNS = 3
    private const val MIN_DIGITS = 4
    private const val MAX_DIGITS = 10

    /** Credential words whose value may be a number alone (a PIN, a code). */
    private val NUMERIC_WORD = Regex("""pass|pwd|pin|otp|code|c[óo]digo|contrase|clave|senha|palavra|密码|口令|验证码|访问码|通行码""", RegexOption.IGNORE_CASE)

    private const val VALUE_GROUP = 4
    private const val VALUE_TRAIL = ".,;:!?)]}…。，；：！？）"

    /** Never a value: Han and full-width or CJK punctuation end it; spaces and quotes too. */
    private const val VALUE = """[^\s"'`”’»」$HAN\u3000-\u303F\uFF00-\uFF0F\uFF1A-\uFF20]{1,200}+"""
    private const val QUOTE = """(["'`“‘«「]?)"""

    /** "code" on its own, not after a word that says it's another kind of code. */
    private const val BARE_CODE = """(?<!(?:zip|postal|error|exit|status|country|area|response|http|return|product|source|color|colour)[ \t]{1,2})code"""

    /** Credential words in English, Spanish and Portuguese, whole words; a plural ("max tokens") isn't one. */
    private const val WORDS = """pass(?:word|phrase|code)|passwd|pwd|pin|otp|token|secret|credential|credencial""" +
        """|(?:api|access|private|secret|ssh|encryption) key""" +
        """|(?:verification|security|access|one-time|recovery|backup|2fa|login) code""" +
        """|contrase[ñn]a|clave (?:de acceso|secreta|privada|de (?:la )?api|api)""" +
        """|c[óo]digo de (?:verificaci[óo]n|verifica[çc][ãa]o|acceso|acesso|seguridad|seguran[çc]a)""" +
        """|senha|palavra-passe|chave (?:de acesso|secreta|privada|d[ae] api|api)|clave|$BARE_CODE"""

    /** A word between the credential and its verb that says it's about something else ("password length is 1024"). */
    private const val ABOUT = """(?:length|limit|size|count|field|policy|rules?|requirements?|budget|usage|window|cost|longitud|tamaño|campo|presupuesto|uso|ventana|costo|coste|comprimento|tamanho|orçamento|janela|custo)(?![\p{L}\p{N}])"""

    /** Up to five words, then `is`/`es`/`é`/`是`, or `:` or `=`. */
    private const val VERB = """((?:[ \t]{1,4}+(?!$ABOUT)[\p{L}\p{N}_'’\-]{1,30}+){0,5}?""" +
        """(?:[ \t]{0,4}+[:=：]|[ \t]{1,4}+(?:is|was|es|era|será|sería|é|seria)(?:[ \t]{1,4}+(?:now|set to))?(?![\p{L}\p{N}_]):?|[ \t]{0,4}+[是为])""" +
        """[ \t]{0,4}+)"""

    private val PROSE = Regex("""(?<![\p{L}\p{N}_])($WORDS)(?![\p{L}\p{N}_])$VERB$QUOTE($VALUE)""", RegexOption.IGNORE_CASE)

    /** Chinese: a credential word, up to six characters, then 是, 为 or a colon ("数据库密码是 hunter2", "密码为123456"). */
    private val PROSE_ZH = Regex(
        """((?i:pin)码|密码|口令|令牌|密钥|私钥|秘钥|验证码|访问码|通行码|凭据|凭证|授权码|安全码)([$HAN]{0,6}?(?:是|为|為|：|:|=)[ \t]{0,4}+)$QUOTE($VALUE)""",
    )
}
