package dev.locus.core.agent

import dev.locus.core.llm.SoundParts
import dev.locus.core.model.SplitSecrets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Removes credentials and bulky binary data from text and JSON before Locus shows it to the user
 * (the "What was sent" viewer), puts it on the clipboard or hands it to another app.
 *
 * Two layers: the exact values the vault holds ([known], plus the parts of structured values such as
 * an MCP session's tokens or the password in an email URL), and patterns for credentials whatever
 * their source: values after a credential's name (`Bearer …`, `x-api-key: …`, `password=…`, `DB_PASSWORD=…`,
 * `"client_secret": "…"`, labelled AWS secret keys and session tokens) and the shapes of well-known keys
 * ([TOKEN_SHAPES]: `sk-…`, Stripe, GitHub, Slack, Google, Telegram, GitLab, Hugging Face and Groq tokens, JWTs, AWS key
 * ids, Bedrock API keys, private key blocks, whole or cut off). Every scrubber in Locus (the viewer, the Activity
 * log, Diagnostics, the publish page, chat exports and shared replies) is built on this class, so a format added
 * here is covered everywhere. Attachment bytes and other base64 blobs become a short label such as `[image, 1.2 MB]`.
 *
 * Every pattern runs in time linear in the text (#685): a match can only start where a run of its characters
 * starts (a lookbehind), and its runs are possessive or bounded, so crafted text can't make it rescan.
 */
class SecretScrubber(
    known: Collection<String> = emptyList(),
    /** What a vault value becomes. The Activity log says which kind it was ([AuditRedactor]). */
    private val vaultLabel: String = SECRET,
    /** What a pattern's match becomes: [SECRET], or a chat export's own `[redacted]`. */
    patternLabel: String = SECRET,
) {
    internal val patterns: List<ScrubRule> = patternsFor(patternLabel)

    /** Longest first, so a value is replaced before any shorter value inside it. */
    internal val secrets: List<String> = known.flatMap(::candidates).filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }

    /** Whether a vault value holds a character a person can't see, so text without it must be searched too. */
    private val secretsHide = secrets.any(SplitSecrets::hasInvisible)

    /**
     * [text] with every known secret and credential-looking token replaced. One split by characters a person can't
     * see (`sk-ab<U+200B>cd…`) is replaced too ([SplitSecrets], #836), and nothing else in the text changes; text without
     * such a character goes the way it always has. A known secret is found with JSON's escapes in it as well. In that text only the patterns [ScrubGuard] can't rule out run (#906);
     * it looks again each time the text changes, so a pattern is always judged on the text it would read.
     */
    fun scrub(text: String): String {
        // Split ones first: the exact pass would otherwise replace the part before the invisible character and leave
        // the rest, which no pattern sees as a secret any more. Without such a character both return the text as it is.
        val split = secretsHide || SplitSecrets.hasInvisible(text)
        var out = if (split || '\\' in text) SplitSecrets.values(text, secrets, vaultLabel, MIN_VALUE) else text
        for (s in secrets) if (out.contains(s)) out = out.replace(s, vaultLabel)
        // A split match's words aren't in the text as written, so nothing is ruled out there.
        var may = if (split) -1 else ScrubGuard.mayMatch(out)
        patterns.forEachIndexed { i, rule ->
            if (may and (1 shl i) == 0) return@forEachIndexed
            if (split) out = rule.replaceSplit(out)
            val next = rule.replace(out)
            if (!split && next != out) may = ScrubGuard.mayMatch(next)
            out = next
        }
        return out
    }

    /**
     * [element] with attachment payloads replaced by labels and every string [scrub]bed. Object keys
     * are kept; only values change, so the structure still reads like the request.
     */
    fun scrub(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> scrubObject(element)
        is JsonArray -> JsonArray(element.map(::scrub))
        is JsonPrimitive -> if (element.isString) JsonPrimitive(scrubString(element.content)) else element
    }

    private fun scrubObject(obj: JsonObject): JsonObject {
        // Anthropic: {"type":"base64","media_type":"image/png","data":"…"}; Gemini's inlineData: {"mimeType":"image/png","data":"…"}.
        val gemini = obj["mimeType"] is JsonPrimitive && obj["data"] is JsonPrimitive
        // Chat Completions' recording: {"data":"…","format":"wav"}.
        val sound = obj["data"] is JsonPrimitive && obj["format"] is JsonPrimitive && obj.size == 2
        val base64Source = gemini || sound || ((obj["type"] as? JsonPrimitive)?.contentOrNull == "base64" && obj["data"] is JsonPrimitive)
        return JsonObject(
            obj.mapValues { (key, value) ->
                if (base64Source && key == "data") {
                    val media = if (sound) "audio/" else (obj[if (gemini) "mimeType" else "media_type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val data = (value as JsonPrimitive).content
                    JsonPrimitive(label(kindOf(media), SoundParts.namedSize(data) ?: decodedSize(data)))
                } else {
                    scrub(value)
                }
            },
        )
    }

    private fun scrubString(text: String): String {
        // A recording in a body to look at is named by its size, never read.
        if (text.startsWith("data:")) SoundParts.namedSize(text)?.let { return label("recording", it) }
        DATA_URL.matchEntire(text)?.let { m -> return label(kindOf(m.groupValues[1]), decodedSize(m.groupValues[2])) }
        if (text.length >= MIN_BLOB && BASE64.matches(text)) return label("base64 data", decodedSize(text))
        return scrub(text)
    }

    companion object {
        const val SECRET = "[secret]"

        /** A whole vault value shorter than this is too generic to replace safely (and too weak to matter). */
        private const val MIN_VALUE = 6

        /** Parts taken out of a structured value must be at least this long. */
        private const val MIN_PART = 8

        /** Shorter base64-alphabet strings are left alone: ids, hashes in prose, and so on. */
        private const val MIN_BLOB = 256

        private val DATA_URL = Regex("""data:([\w.+-]+/[\w.+-]+);base64,([A-Za-z0-9+/=\s]*)""")
        private val BASE64 = Regex("""[A-Za-z0-9+/=_\-\r\n]+""")

        /**
         * AWS secret access keys and session tokens by their labels: `aws_secret_access_key = …` (~/.aws/credentials),
         * `"secretAccessKey":"…"` (SDKs, and Locus's own stored keys), `aws_session_token`, `sessionToken`, and the
         * `x-amz-security-token: …` header. The value is a base64-alphabet run of 16 or more with a digit in it, ending
         * where a word does: a variable name or a call (`sessionToken = creds.sessionToken`) isn't a value. The label
         * can't start inside a value's run, so `secretAccessKey=` repeated is read once, not once per label (#685).
         */
        internal val AWS_LABELLED = Regex(
            """(?i)(?<![A-Za-z0-9+/=])$AWS_NAME""" +
                """(["']?\s{0,8}+[:=]\s{0,8}+["']?)(?=[A-Za-z+/=]*+\d)[A-Za-z0-9+/=]{16,}+$AWS_VALUE_END""",
        )

        /**
         * A secret access key after its label even without a digit: AWS's are exactly 40 characters of `A-Za-z0-9+/`,
         * which a name in code (`secretAccessKey = creds.secretAccessKey`) rarely is. Session tokens keep the digit rule.
         */
        internal val AWS_SECRET_KEY = Regex(
            """(?i)\b((?:aws_)?secret_?access_?key)(["']?\s{0,8}+[:=]\s{0,8}+["']?)[A-Za-z0-9+/]{40}$AWS_VALUE_END""",
        )

        internal const val AWS_NAME = """\b((?:aws_)?secret_?access_?key|(?:aws_)?session_?token|x-amz-security-token)"""

        /** Where an AWS value ends: not inside a longer run, a name (`_`, `-`), a call (`(`) or a dotted name. */
        private const val AWS_VALUE_END = """(?![A-Za-z0-9+/=_(\-]|\.\w)"""

        /**
         * A credential's name (group 1): the variable's own prefix if it has one (`DB_`, `OPENAI_`, `client_`, `x-goog-`,
         * `--`), then the word. It starts where a name does, so a run of names is tried once per name. Session and
         * security tokens are left to [AWS_LABELLED], which asks their values for a digit.
         */
        internal const val CREDENTIAL_NAME = """(?<![A-Za-z0-9_.\-])([A-Za-z0-9_.\-]{0,60}?""" +
            """(?:api[_-]?key|authorization|passw(?:or)?d|secret(?:[_-]?key)?|private[_-]?key(?:[_-]?id)?""" +
            """|(?<!session|session_|session-|security-)token))"""

        /** Between the name and the value (group 2): `=`, `:` or `:=`, spaces and quotes; never a comparison (`==`). */
        internal const val ASSIGN = """(["'`]?\s{0,8}+(?::=|[:=](?!=))\s{0,8}+["'`]?)"""

        /**
         * A placeholder, not a password: `${…}`, `$NAME` (capitals, digits and `_`) or a template's `$name`/`$dbPass`
         * (letters and `_`, starting lowercase), a closed `<your key>`, `{{ … }}`, `{name}` (an f-string or JSX) and a
         * format specifier (`%s`, `%d`, `%1$s`, `%(name)s`). Each is closed or ends the value, and the `$` names are
         * case-exact under the pattern's `(?i)`, so `$Up3rS3cret!`, `$Hunter2Pass`, `{k9#Qw7zP`, `<x9Lk!2pq` and
         * `%Tg7&kq2Z` are values. Every repeat is bounded.
         */
        private const val PLACEHOLDER = """\x24\{[^}\s"'`]{0,80}+\}""" +
            """|(?-i:\x24(?:[A-Z_][A-Z0-9_]{0,60}+|[a-z_][A-Za-z_]{0,60}+))(?![^\s"'`,;&)\]}])""" +
            """|\{[A-Za-z_][\w.]{0,60}+\}(?![^\s"'`,;&)\]}/])""" +
            """|<[^<>\r\n]{1,60}+>|\{\{[^}\r\n]{0,80}+\}\}""" +
            """|%(?:\(\w{1,40}+\)|\d{1,2}+\x24)?[-+ #0]?\d{0,3}+(?:\.\d{1,3}+)?[sdifrxXeEgGc](?![^\s"'`,;&)\]}])"""

        /**
         * Never a value, quoted or not: what's already scrubbed, a `Bearer` header (its own pattern), a private key
         * block (left whole for [TOKEN_SHAPES]), a [PLACEHOLDER] or a type.
         */
        private const val NOT_A_VALUE = """(?!\[secret|\[redacted|(?:bearer|basic)\s|-----|$PLACEHOLDER""" +
            """|(?:string|number|boolean|integer|object|undefined|optional|required|unknown)(?![A-Za-z0-9_]))"""

        /**
         * A plain name followed by `;` is a statement's end (`this.password = password;`), unless it is one `key=value`
         * of a `key=value;key=value` run, a connection string (`Server=db;User Id=sa;Password=myPassword;`): the value
         * follows `key=value;` or is followed by `;key=`. Bounded lookbehind and lookahead.
         */
        private const val CONNECTION_VALUE = """(?=[A-Za-z_]{1,80}+;)(?:(?<=[\w"']=[^;\s=]{1,60};[ ]{0,3}[A-Za-z0-9_.\-]{1,60}=)""" +
            """|(?=[A-Za-z_]{1,80}+;[ ]{0,3}+[A-Za-z][\w .\-]{0,30}+=))"""

        /** What follows a plain name when it isn't a value: a bracket, comma, `?`, `=`, `;` and the like. */
        private const val PLAIN_NAME_THEN_CODE = """(?![A-Za-z_]{1,80}+\s{0,4}+[)\],;?|>{=])"""

        /**
         * Not quoted, so possibly code: never a call, a member or an index (`z.string()`, `process.env.KEY`,
         * `prefs.token`, `getToken()`), nor a plain name a bracket, comma, `?` or `=` follows (`login(password: String)`,
         * `password = password)`). A `;` after a plain name ends a statement, unless it is a `key=value;key=value` run
         * ([CONNECTION_VALUE]: `Password=myPassword;`).
         */
        private const val NOT_CODE = """(?![A-Za-z_\x24][\w\x24]{0,80}+(?:\.[A-Za-z_\x24]|[(\[<]|\?\.|!!|::))""" +
            """(?:$PLAIN_NAME_THEN_CODE|$CONNECTION_VALUE)"""

        /**
         * [NOT_CODE] for a value right after `=`: a dotted value is code only when every segment is a plain name and
         * the last has no digits (`self.password`, `process.env.KEY`) or a call or index follows (`config.get2()`);
         * `john.doe2024` and `my.pass1` are passwords. A dotted value is also code after `val`, `var`, `let`, `const`
         * and `final` on the line (looked back for only when the value has a dot, which keeps the cost down).
         */
        private const val NOT_CODE_AFTER_EQUALS = """(?![A-Za-z_\x24][\w\x24]{0,40}+(?:\.[A-Za-z_\x24][\w\x24]{0,40}+){0,6}+""" +
            """(?:[(\[<]|\?\.|!!|::))""" +
            """(?!(?:[A-Za-z_\x24][\w\x24]{0,40}+\.){1,6}+[A-Za-z_\x24]++(?![\w\x24]))""" +
            """(?:(?![\w\x24]{1,40}+\.)|(?=[\w\x24]{1,40}+\.)(?<!\b(?:val|var|let|const|final)\s{1,4}[^\r\n]{0,80}))""" +
            """(?:$PLAIN_NAME_THEN_CODE|$CONNECTION_VALUE)"""

        /**
         * After a space, a value that is one plain word (`token = response`, `self.password = password`) is code, not a
         * password; except after a colon under any name but a token's, where it is YAML (`password: changeme`).
         */
        private const val NOT_A_WORD = """(?![A-Za-z_]{1,200}+(?![^\s"',;&]))"""

        /** A plain word after `name: `, unless the name is a token's (`token: AuthToken | null` is a type). */
        private const val YAML_WORD = """(?<=:[ \t]{1,8})(?<!token["']?[ \t]{0,8}:[ \t]{1,8})"""

        /**
         * A letters-only word after a spaced `=` in an INI, TOML or properties line: the line starts with the name
         * (`self.` and `this.` members are code) and the word ends it, or a `#` comment does. Not for a token's name
         * (`token = response`) and not a word that is itself a credential's name (`password = password`).
         */
        private const val INI_WORD = """(?<=(?m:^)[ \t]{0,20}+(?!(?:self|this|cls)\.)["']?[\w.\-]{1,70}["']?[ \t]{0,8}=[ \t]{1,8})""" +
            """(?<!token["']?[ \t]{0,8}=[ \t]{1,8})""" +
            """(?!(?:password|passwd|secret|token|apikey|key|value|string|none|null|nil|true|false|undefined)(?![A-Za-z]))""" +
            """(?=[A-Za-z]++[ \t]*+(?:\#|\r?+(?:\n|\z)))"""

        /**
         * Where a credential's value starts: quoted, right after `=`/`:` (`DB_PASSWORD=hunter2…`, `--password=…`), or after a
         * space when it isn't a plain word (`password: s3cr3t-value`) or is the only word of an INI line
         * (`password = correcthorse`).
         */
        private const val VALUE_START = NOT_A_VALUE +
            """(?:(?<=["'`])|(?<=:)$NOT_CODE|(?<==)$NOT_CODE_AFTER_EQUALS|(?<=\s)$NOT_CODE(?:$NOT_A_WORD|$YAML_WORD|$INI_WORD))"""

        private val SCHEME_VALUE = NamedValue("""\b(bearer|basic)\s++""", least = 8) { times -> """[A-Za-z0-9._~+/=\-]$times""" }

        /** `Bearer …` and `Basic …`: the credential after the scheme. Ordinary words there stay ([SchemeWords]). */
        internal val BEARER = SCHEME_VALUE.regex

        private val CREDENTIAL_VALUE = NamedValue(CREDENTIAL_NAME + ASSIGN + VALUE_START, least = 6) { times ->
            """(?:(?=[\x24<{%])[^\s"'`,;]$times|[^\s"'`,;&]$times)"""
        }

        /**
         * A value under a credential's name: `password=…`, `DB_PASSWORD=…`, `x-api-key: …`, `"client_secret": "…"`,
         * `"private_key_id": "…"`, `token: …` (#684). Names in prose and code (`max_tokens: 4096`, `val token: String`,
         * `Set GITHUB_TOKEN in CI`) are left alone; see [VALUE_START]. A
         * value has six characters at least and is read once (possessive). One that starts like a placeholder but isn't
         * one (`$Up3rS3cret!`, `%Tg7&kq2Z`) may hold `&`.
         */
        internal val CREDENTIAL = CREDENTIAL_VALUE.regex

        // Named so the deploy guard (integrations/SiteSafety.kt) can treat them specially in whole files.
        internal val SK_KEY = Regex("""\bsk-[A-Za-z0-9_\-]{16,}+""")
        internal val XAPP = Regex("""\bxapp-[A-Za-z0-9\-]{10,}+""")
        internal val GOOGLE_API_KEY = Regex("""\bAIza[0-9A-Za-z_\-]{30,}+""")

        /** Telegram bot tokens: `<bot id>:<35 characters>`, also inside `https://api.telegram.org/bot<token>/…`. */
        internal val TELEGRAM = Regex("""(?<![0-9])[0-9]{8,12}:[A-Za-z0-9_\-]{30,}+""")
        internal val PK_RK = Regex("""\b(?:pk|rk)-[A-Za-z0-9_\-]{16,}+""")

        /** Stripe secret and restricted keys, live and test (`sk_live_…`, `rk_test_…`). Publishable `pk_` keys ship in pages. */
        internal val STRIPE_KEY = Regex("""\b[sr]k_(?:live|test)_[A-Za-z0-9]{16,}+""")

        /**
         * JSON Web Tokens: three base64url segments. One starts only where a base64url run does, and each segment is
         * read once, so a long run of `eyJ…-` without dots costs one pass (#685).
         */
        internal val JWT = Regex("""(?<![A-Za-z0-9_\-])eyJ[A-Za-z0-9_\-]{8,}+\.[A-Za-z0-9_\-]{8,}+\.[A-Za-z0-9_\-]{8,}+""")

        /** AWS access key IDs: long-term (`AKIA`), temporary from STS (`ASIA`), and the `ABIA`/`ACCA` service kinds. */
        internal val AWS_KEY_ID = Regex("""\b(?:AKIA|ASIA|ABIA|ACCA)[0-9A-Z]{16}\b""")

        /**
         * Amazon Bedrock API keys on their own (after `Bearer` the label pattern already takes them): long-term keys are
         * `ABSK` and standard base64 (about 132 characters in all), short-term ones `bedrock-api-key-` and the base64
         * of a presigned URL. 60 base64 characters at least, so words (`ABSKILL`) don't match; not inside another
         * base64 run (a font in a data URL).
         */
        internal val BEDROCK_API_KEY = Regex("""(?<![A-Za-z0-9+/])(?:ABSK|bedrock-api-key-)[A-Za-z0-9+/]{60,}+={0,2}""")

        /** A private key block's BEGIN line, its kind (`RSA `, `ENCRYPTED `, `OPENSSH `) bounded. */
        internal const val PEM_BEGIN = """-----BEGIN [A-Z ]{0,40}?PRIVATE KEY-----"""

        /**
         * A whole private key block, BEGIN to END, headers (`Proc-Type:`, `DEK-Info:`) and all. Its body runs to the
         * next BEGIN or END line and no further, so a BEGIN with no END is read up to the next BEGIN only (#685); the
         * body's loop is possessive and bounded (a key's body has a few dashes at most), so a long key can't overflow a
         * small stack or ICU's backtracking limit on Android.
         */
        internal val PRIVATE_KEY = Regex("""$PEM_BEGIN(?:[^-]++|-(?!----(?:BEGIN|END) )){0,4096}+-----END [A-Z ]{0,40}?PRIVATE KEY-----""")

        /**
         * A private key block cut off before its END line (a `take(2000)`, a truncated log line): from BEGIN through
         * any encryption headers to the end of the base64 run, its lines broken by real or JSON-escaped (`\n`) line breaks.
         */
        internal val TRUNCATED_PRIVATE_KEY = Regex(
            PEM_BEGIN + """(?:$PEM_BREAK[A-Za-z][A-Za-z\-]{0,40}+:[^\r\n\\]{0,200}+)*+(?:$PEM_BREAK){0,2}+""" +
                """[A-Za-z0-9+/=]++(?:$PEM_BREAK[A-Za-z0-9+/=]++)*+""",
        )
        private const val PEM_BREAK = """[ \t]*+(?:\r?\n|\\r\\n|\\n)[ \t]*+"""

        /**
         * The shapes of well-known keys and tokens, where the whole match is the secret. Also what the deploy guard
         * (integrations/SiteSafety.kt) scans whole files for.
         */
        val TOKEN_SHAPES: List<Regex> = listOf(
            SK_KEY,
            Regex("""\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}+\b"""),
            Regex("""\bgithub_pat_[A-Za-z0-9_]{20,}+\b"""),
            Regex("""\bxox[abprs]-[A-Za-z0-9\-]{10,}+"""),
            XAPP,
            Regex("""https://hooks\.slack\.com/(?:services|workflows|triggers)/[A-Za-z0-9/_\-]{10,}+"""),
            GOOGLE_API_KEY,
            Regex("""\bya29\.[A-Za-z0-9_\-]{20,}+"""),
            TELEGRAM,
            Regex("""\bgsk_[A-Za-z0-9]{20,}+"""),
            Regex("""\bhf_[A-Za-z0-9]{20,}+"""),
            Regex("""\bglpat-[A-Za-z0-9_\-]{20,}+"""),
            PK_RK,
            STRIPE_KEY,
            // Private key blocks (whole, then cut off), JWTs, AWS access key ids and Bedrock API keys.
            PRIVATE_KEY,
            TRUNCATED_PRIVATE_KEY,
            JWT,
            AWS_KEY_ID,
            BEDROCK_API_KEY,
        )

        /** Every pattern [scrub] runs, in order: [ScrubAnchors] has an anchor for each (its test checks). */
        internal val RULES: List<Regex> get() = patternsFor(SECRET).map { it.regex }

        /** Credentials found by the words around them, then the shapes; each match becomes [label]. */
        private fun patternsFor(label: String): List<ScrubRule> = listOf(
            NamedValueRule(SCHEME_VALUE, 1, " $label", SchemeWords::ordinary, NamedValueRule.CREDENTIALS + BEARER),
            NamedValueRule(CREDENTIAL_VALUE, 2, label),
            ScrubRule(AWS_LABELLED, 2, label),
            ScrubRule(AWS_SECRET_KEY, 2, label),
        ) + TOKEN_SHAPES.map { ScrubRule(it, 0, label) }

        /**
         * What to look for in the transcript for one vault value: the value itself and, for structured
         * values, the parts a tool might echo on their own (JSON string fields, whitespace-separated
         * tokens, the password in a `scheme://user:password@host` URL). A PEM block's BEGIN and END lines are
         * left out (`-----BEGIN` and `KEY-----` are in every key); its base64 body, whole and line by line, is kept.
         *
         * A value is taken as it is: the vault's values come through SecretStore.valuesForScrubbing, which already
         * gives only the secret parts of a provider's cloud credential (CloudSecrets.secretParts), so a key file's
         * project ID and `googleapis.com` addresses never get here, while any other entry is scrubbed whole.
         */
        internal fun candidates(value: String): List<String> {
            val v = value.trim()
            if (v.length < MIN_VALUE) return emptyList()
            val parts = mutableListOf<String>()
            runCatching { Json.parseToJsonElement(v) }.getOrNull()?.let { collectStrings(it, parts) }
            val unmarked = PEM_MARKER.replace(v, " ")
            if (unmarked != v) parts += unmarked.filterNot(Char::isWhitespace)
            unmarked.split(Regex("\\s+")).forEach { token ->
                parts += token
                USERINFO.find(token)?.let { m ->
                    val password = m.groupValues[1]
                    parts += password
                    parts += runCatching { java.net.URLDecoder.decode(password, "UTF-8") }.getOrDefault(password)
                }
            }
            return listOf(v) + parts.map { it.trim() }.filter { it.length >= MIN_PART && it != v }
        }

        private val USERINFO = Regex("""://[^/\s:]*:([^@\s/]+)@""")
        private val PEM_MARKER = Regex("""-----(?:BEGIN|END) [A-Z0-9 ]+-----""")

        private fun collectStrings(e: JsonElement, into: MutableList<String>) {
            when (e) {
                is JsonObject -> e.values.forEach { collectStrings(it, into) }
                is JsonArray -> e.forEach { collectStrings(it, into) }
                is JsonPrimitive -> if (e.isString) into += e.content
            }
        }

        private fun kindOf(mediaType: String) = when {
            mediaType.startsWith("image/") -> "image"
            mediaType.startsWith("audio/") -> "recording"
            mediaType == "application/pdf" -> "PDF"
            mediaType.isBlank() -> "file"
            else -> mediaType
        }

        private fun label(kind: String, bytes: Long) = "[$kind, ${readableBytes(bytes)}]"

        /** Bytes the base64 text decodes to. */
        internal fun decodedSize(base64: String): Long {
            val chars = base64.count { !it.isWhitespace() }
            val padding = base64.trimEnd().takeLastWhile { it == '=' }.length
            return (chars.toLong() * 3 / 4 - padding).coerceAtLeast(0)
        }

        fun readableBytes(bytes: Long): String = when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "%.1f KB".format(java.util.Locale.ROOT, bytes / 1024.0)
            else -> "%.1f MB".format(java.util.Locale.ROOT, bytes / (1024.0 * 1024.0))
        }
    }
}
